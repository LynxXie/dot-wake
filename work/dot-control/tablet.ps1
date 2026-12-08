#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidateSet('status', 'battery', 'apps', 'open', 'navigate', 'screen', 'tap', 'swipe', 'longpress', 'input', 'pair')]
    [string] $Action,

    [ValidateLength(1, 180)]
    [string] $App,

    [ValidateSet('home', 'back', 'recents')]
    [string] $Key,

    [ValidatePattern('^[a-f0-9]{32}$')]
    [string] $ScreenId,

    [ValidateRange(0, 1599)]
    [int] $X,

    [ValidateRange(0, 1599)]
    [int] $Y,

    [ValidateRange(0, 1599)]
    [int] $X2,

    [ValidateRange(0, 1599)]
    [int] $Y2,

    [ValidateRange(150, 1200)]
    [int] $DurationMs,

    [switch] $Quick,

    [string] $Text,

    [string] $TextFile,

    [switch] $Clipboard,

    [string] $StateDir = (Join-Path $PSScriptRoot '.state')
)

$ErrorActionPreference = 'Stop'
if (($Action -eq 'open') -ne [bool]$App) {
    throw 'Use -App only with -Action open.'
}
if (($Action -eq 'navigate') -ne [bool]$Key) {
    throw 'Use -Key only with -Action navigate.'
}
if (($Action -eq 'pair') -ne [bool]$Clipboard) {
    throw 'Use -Clipboard only with -Action pair.'
}
$hasX = $PSBoundParameters.ContainsKey('X')
$hasY = $PSBoundParameters.ContainsKey('Y')
$hasX2 = $PSBoundParameters.ContainsKey('X2')
$hasY2 = $PSBoundParameters.ContainsKey('Y2')
$hasDuration = $PSBoundParameters.ContainsKey('DurationMs')
$hasText = $PSBoundParameters.ContainsKey('Text')
$hasTextFile = $PSBoundParameters.ContainsKey('TextFile')
if ($Quick -and $Action -ne 'screen') { throw 'Use -Quick only with -Action screen.' }
if ($Action -in @('tap', 'swipe', 'longpress')) {
    if (-not ($ScreenId -and $hasX -and $hasY)) { throw 'Touch actions require -ScreenId, -X and -Y.' }
    if ($Action -eq 'swipe') {
        if (-not ($hasX2 -and $hasY2) -or ($X -eq $X2 -and $Y -eq $Y2)) { throw 'Swipe requires distinct -X2 and -Y2 endpoints.' }
    }
    elseif ($hasX2 -or $hasY2) { throw 'Use -X2 and -Y2 only with swipe.' }
    if ($Action -eq 'tap' -and $hasDuration) { throw 'Use -DurationMs with swipe or longpress.' }
    if ($Action -eq 'longpress' -and $hasDuration -and $DurationMs -lt 500) { throw 'Longpress requires at least 500 ms.' }
}
elseif ($Action -eq 'input') {
    if (-not $ScreenId -or $hasX -or $hasY -or $hasX2 -or $hasY2 -or $hasDuration -or $hasText -eq $hasTextFile) {
        throw 'Use -Action input with -ScreenId and exactly one of -Text or -TextFile.'
    }
}
elseif ($ScreenId -or $hasX -or $hasY -or $hasX2 -or $hasY2 -or $hasDuration) {
    throw 'Use -ScreenId with a touch or input action, and coordinates only with touch actions.'
}
if ($Action -ne 'input' -and ($hasText -or $hasTextFile)) {
    throw 'Use -Text or -TextFile only with -Action input.'
}

if ($Action -eq 'pair') {
    $python = Get-Command python.exe -CommandType Application -ErrorAction Stop | Select-Object -First 1
    & $python.Source -X utf8 (Join-Path $PSScriptRoot 'relay.py') --state-dir $StateDir pair --clipboard
    exit $LASTEXITCODE
}

$body = @{ action = $Action.ToLowerInvariant() }
if ($App) {
    if ($App -in @('chatgpt', 'deepseek', 'settings', 'bluetooth')) { $App = $App.ToLowerInvariant() }
    $body.app = $App
}
if ($Key) { $body.key = $Key.ToLowerInvariant() }
if ($ScreenId) { $body.screen_id = $ScreenId.ToLowerInvariant() }
if ($Quick) { $body.quick = $true }
if ($hasX) { $body.x = $X; $body.y = $Y }
if ($Action -eq 'swipe') {
    $body.x2 = $X2
    $body.y2 = $Y2
    $body.duration_ms = $hasDuration ? $DurationMs : 350
}
if ($Action -eq 'longpress') { $body.duration_ms = $hasDuration ? $DurationMs : 600 }
if ($Action -eq 'input') {
    if ($hasTextFile) {
        $file = (Resolve-Path -LiteralPath $TextFile).Path
        $Text = [IO.File]::ReadAllText($file, [Text.UTF8Encoding]::new($false, $true))
    }
    $body.text = $Text.Replace("`r`n", "`n")
    $textBytes = [Text.UTF8Encoding]::new($false, $true).GetBytes($body.text)
    if ($textBytes.Length -lt 1 -or $textBytes.Length -gt 4096) { throw 'Input must be 1 to 4096 UTF-8 bytes.' }
}

$config = Get-Content -LiteralPath (Join-Path $StateDir 'relay.json') -Raw | ConvertFrom-Json
$port = [int]$config.admin_port
if ($port -lt 1024 -or $port -gt 65535 -or $config.admin_token -notmatch '^[A-Za-z0-9_-]{43}$') {
    throw 'The local relay configuration is invalid.'
}
$request = @{
    Uri = "http://127.0.0.1:$port/v1/control"
    Method = 'Post'
    NoProxy = $true
    MaximumRedirection = 0
    TimeoutSec = 37
    SkipHttpErrorCheck = $true
    ContentType = 'application/json; charset=utf-8'
    Headers = @{ Authorization = "Bearer $($config.admin_token)" }
    Body = $body | ConvertTo-Json -Compress
}
$result = Invoke-RestMethod @request
$result | ConvertTo-Json -Compress -Depth 5
exit ([int](-not $result.ok))
