#!/usr/bin/env pwsh
<#
.SYNOPSIS
CI / release evaluation gate for java-harness (B2).

.DESCRIPTION
Logs in as an eval user, starts an evaluation run (optionally against an explicit or
auto-selected baseline), polls it to a terminal state, writes a JSON report with the full
RunDetail plus summary to -ReportDir and exits with:
  0 = COMPLETED and gate.passed and (FailOnRegression ? no regression : true)
  1 = gate/regression/run failure or API error (or login/argument error)
  2 = timeout waiting for the run to reach a terminal state

Compatible with Windows PowerShell 5.1+ and PowerShell 7+. Uses only Invoke-WebRequest /
ConvertFrom-Json / ConvertTo-Json (no python/jq dependency). JSON report files are kept
whenever a run was started (including timeouts/API errors).

.PARAMETER BaseUrl
Backend API base URL. Default: $env:EVAL_BASE_URL or http://localhost:9081/api.

.PARAMETER Username
Eval username. Default: $env:EVAL_USERNAME or mofete.

.PARAMETER Password
Eval password. Default: $env:EVAL_PASSWORD or mofete123 (change in production / prefer env).

.PARAMETER Suite
Suite id to run. Default: conversation-understanding.

.PARAMETER Epochs
Epochs per case. Default: 3.

.PARAMETER BaselineRunId
Explicit baseline run id. When empty, the newest COMPLETED same-suite run whose name does
not start with [CANARY] or [CI] is selected (none -> run without baseline).

.PARAMETER FailOnRegression
Fail when baselineComparison.regression is true. Default: $true.

.PARAMETER IgnoreRegression
Do not fail on baseline regression (gate failure still fails).

.PARAMETER TimeoutSeconds
Overall timeout waiting for terminal status. Default: 1800.

.PARAMETER PollSeconds
Poll interval in seconds. Default: 5.

.PARAMETER ReportDir
Directory for JSON reports. Default: eval-reports.

.PARAMETER Name
Run name. Default: "[CI] <suite> <UTC timestamp>".
#>
#requires -Version 5.1
[CmdletBinding()]
param(
    [string]$BaseUrl = '',
    [string]$Username = '',
    [string]$Password = '',
    [string]$Suite = 'conversation-understanding',
    [int]$Epochs = 3,
    [string]$BaselineRunId = '',
    [bool]$FailOnRegression = $true,
    [switch]$IgnoreRegression,
    [int]$TimeoutSeconds = 1800,
    [int]$PollSeconds = 5,
    [string]$ReportDir = 'eval-reports',
    [string]$Name = '',
    [Alias('h')]
    [switch]$Help
)

$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

if ($Help) {
    Write-Host @'
Usage: ./scripts/eval-gate.ps1 [options]

Run an evaluation gate against a deployed java-harness backend and write a JSON report.

Options:
  -BaseUrl URL             Backend API base URL (default: $env:EVAL_BASE_URL or http://localhost:9081/api)
  -Username USER           Eval username (default: $env:EVAL_USERNAME or mofete)
  -Password PASS           Eval password (default: $env:EVAL_PASSWORD or mofete123;
                           change the default password in production / prefer env vars)
  -Suite ID                Suite id to run (default: conversation-understanding)
  -Epochs N                Epochs per case (default: 3)
  -BaselineRunId ID        Explicit baseline run id; when omitted the newest
                           COMPLETED same-suite run whose name does not start with
                           [CANARY] or [CI] is selected (none -> no baseline)
  -FailOnRegression BOOL   Fail when baselineComparison.regression is true (default: true)
  -IgnoreRegression        Do not fail on baseline regression (gate failure still fails)
  -TimeoutSeconds N        Overall timeout waiting for terminal status (default: 1800)
  -PollSeconds N           Poll interval (default: 5)
  -ReportDir DIR           Directory for JSON reports (default: eval-reports)
  -Name NAME               Run name (default: "[CI] <suite> <UTC timestamp>")
  -Help, -h                Show this help

Exit codes: 0 pass, 1 gate/regression/run/API failure, 2 timeout.
The JSON report is kept whenever a run was started (including timeouts/API errors).
'@
    exit 0
}

if ([string]::IsNullOrWhiteSpace($BaseUrl)) {
    if (-not [string]::IsNullOrWhiteSpace($env:EVAL_BASE_URL)) { $BaseUrl = $env:EVAL_BASE_URL }
    else { $BaseUrl = 'http://localhost:9081/api' }
}
if ([string]::IsNullOrWhiteSpace($Username)) {
    if (-not [string]::IsNullOrWhiteSpace($env:EVAL_USERNAME)) { $Username = $env:EVAL_USERNAME }
    else { $Username = 'mofete' }
}
if ([string]::IsNullOrWhiteSpace($Password)) {
    if (-not [string]::IsNullOrWhiteSpace($env:EVAL_PASSWORD)) { $Password = $env:EVAL_PASSWORD }
    else { $Password = 'mofete123' }
}

$BaseUrl = $BaseUrl.Trim()
while ($BaseUrl.EndsWith('/')) { $BaseUrl = $BaseUrl.Substring(0, $BaseUrl.Length - 1) }
if ([string]::IsNullOrWhiteSpace($BaseUrl)) { Write-Host '[eval-gate] ERROR: -BaseUrl must not be empty' -ForegroundColor Red; exit 1 }
if ([string]::IsNullOrWhiteSpace($Suite)) { Write-Host '[eval-gate] ERROR: -Suite must not be empty' -ForegroundColor Red; exit 1 }
if ($Epochs -lt 1) { Write-Host '[eval-gate] ERROR: -Epochs must be >= 1' -ForegroundColor Red; exit 1 }
if ($TimeoutSeconds -lt 1) { Write-Host '[eval-gate] ERROR: -TimeoutSeconds must be >= 1' -ForegroundColor Red; exit 1 }
if ($PollSeconds -lt 1) { Write-Host '[eval-gate] ERROR: -PollSeconds must be >= 1' -ForegroundColor Red; exit 1 }

function Write-Info([string]$Message) {
    Write-Host "[eval-gate] $Message"
}

function Fail([string]$Message) {
    Write-Host "[eval-gate] ERROR: $Message" -ForegroundColor Red
    exit 1
}

function Convert-JsonSafe([string]$Text) {
    if ([string]::IsNullOrWhiteSpace($Text)) { return $null }
    try { return ($Text | ConvertFrom-Json) } catch { return $null }
}

function Invoke-HttpJson {
    param(
        [string]$Method,
        [string]$Uri,
        [string]$Body,
        $Session,
        [int]$TimeoutSec = 120
    )
    $params = @{
        Uri = $Uri
        Method = $Method
        WebSession = $Session
        TimeoutSec = $TimeoutSec
        ErrorAction = 'Stop'
    }
    if ($PSVersionTable.PSVersion.Major -lt 6) {
        $params['UseBasicParsing'] = $true
    }
    if ($PSBoundParameters.ContainsKey('Body') -and $null -ne $Body) {
        $params['ContentType'] = 'application/json'
        $params['Body'] = [System.Text.Encoding]::UTF8.GetBytes($Body)
    }
    try {
        $resp = Invoke-WebRequest @params
        return [pscustomobject]@{
            StatusCode = [int]$resp.StatusCode
            Content = [string]$resp.Content
            Error = $null
        }
    } catch {
        $status = 0
        $content = ''
        $errMessage = $_.Exception.Message
        try {
            $webResp = $_.Exception.Response
            if ($null -ne $webResp) {
                $status = [int]$webResp.StatusCode
                $stream = $null
                try { $stream = $webResp.GetResponseStream() } catch { $stream = $null }
                if ($null -ne $stream) {
                    $reader = New-Object System.IO.StreamReader($stream, [System.Text.Encoding]::UTF8)
                    $content = $reader.ReadToEnd()
                    $reader.Close()
                }
            }
        } catch { }
        if ([string]::IsNullOrEmpty($content) -and $null -ne $_.ErrorDetails) {
            try { $content = [string]$_.ErrorDetails.Message } catch { }
        }
        if ($status -eq 0) { $status = -1 }
        return [pscustomobject]@{
            StatusCode = $status
            Content = $content
            Error = $errMessage
        }
    }
}

$failOnRegressionEffective = $FailOnRegression -and (-not $IgnoreRegression)
$RunTs = (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmssZ')
if ([string]::IsNullOrWhiteSpace($Name)) {
    $Name = "[CI] $Suite $RunTs"
}

if (-not (Test-Path -LiteralPath $ReportDir)) {
    New-Item -ItemType Directory -Force -Path $ReportDir | Out-Null
}
$ReportDirAbs = (Resolve-Path -LiteralPath $ReportDir).Path

$script:ReportPath = ''

function Write-Report {
    param(
        $Detail,
        [bool]$TimedOut,
        [string]$ReportPath
    )
    $run = $null
    $metrics = $null
    $gate = $null
    $baseline = $null
    if ($null -ne $Detail) {
        if ($null -ne $Detail.run) { $run = $Detail.run }
        if ($null -ne $Detail.metrics) { $metrics = $Detail.metrics }
        if ($null -ne $Detail.gate) { $gate = $Detail.gate }
        if ($null -ne $Detail.baselineComparison) { $baseline = $Detail.baselineComparison }
    }
    $counts = $null
    $safety = $null
    if ($null -ne $metrics) {
        if ($null -ne $metrics.counts) { $counts = $metrics.counts }
        if ($null -ne $metrics.safety) { $safety = $metrics.safety }
    }

    $gatePassed = $null
    if ($null -ne $gate -and $null -ne $gate.passed) { $gatePassed = [bool]$gate.passed }
    elseif ($null -ne $run -and $null -ne $run.gatePassed) { $gatePassed = [bool]$run.gatePassed }

    $passAt1 = $null
    if ($null -ne $metrics -and $null -ne $metrics.passAt1) { $passAt1 = $metrics.passAt1 }
    elseif ($null -ne $run -and $null -ne $run.passAt1) { $passAt1 = $run.passAt1 }

    $passAtK = $null
    if ($null -ne $metrics -and $null -ne $metrics.passAtK -and $null -ne $metrics.passAtK.value) {
        $passAtK = $metrics.passAtK.value
    }
    $passAtHatK = $null
    if ($null -ne $metrics -and $null -ne $metrics.passHatK -and $null -ne $metrics.passHatK.value) {
        $passAtHatK = $metrics.passHatK.value
    }

    $coverage = $null
    if ($null -ne $counts -and $null -ne $counts.coverage) { $coverage = $counts.coverage }
    elseif ($null -ne $run -and $null -ne $run.coverage) { $coverage = $run.coverage }

    $safetyViolations = $null
    if ($null -ne $safety -and $null -ne $safety.violations) { $safetyViolations = $safety.violations }

    $baselineRegression = $null
    $regressions = @()
    if ($null -ne $baseline) {
        if ($null -ne $baseline.regression) { $baselineRegression = [bool]$baseline.regression }
        if ($null -ne $baseline.regressions) { $regressions = @($baseline.regressions) }
    }
    $reasons = @()
    if ($null -ne $gate -and $null -ne $gate.reasons) { $reasons = @($gate.reasons) }
    $status = $null
    if ($null -ne $run) { $status = [string]$run.status }

    if ([string]::IsNullOrWhiteSpace($ReportPath)) {
        $shortId = ($script:RunId -replace '[^A-Za-z0-9]', '')
        if ($shortId.Length -gt 8) { $shortId = $shortId.Substring(0, 8) }
        if ([string]::IsNullOrWhiteSpace($shortId)) { $shortId = 'run' }
        $safeSuite = ($script:Suite -replace '[^A-Za-z0-9._-]', '_')
        if ([string]::IsNullOrWhiteSpace($safeSuite)) { $safeSuite = 'suite' }
        $ReportPath = Join-Path $script:ReportDirAbs ("{0}-{1}-{2}.json" -f $safeSuite, $script:RunTs, $shortId)
    }

    $summary = [ordered]@{
        gatePassed = $gatePassed
        passAt1 = $passAt1
        passAtK = $passAtK
        passAtHatK = $passAtHatK
        coverage = $coverage
        safetyViolations = $safetyViolations
        baselineRegression = $baselineRegression
        regressions = $regressions
        reasons = $reasons
        status = $status
        timedOut = $TimedOut
        reportPath = $ReportPath
    }
    $report = [ordered]@{
        generatedAt = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
        runDetail = $Detail
        summary = $summary
    }
    $json = $report | ConvertTo-Json -Depth 100
    [System.IO.File]::WriteAllText($ReportPath, $json + "`n", (New-Object System.Text.UTF8Encoding($false)))
    return $ReportPath
}

function Show-Summary([string]$ReportPath) {
    $text = [System.IO.File]::ReadAllText($ReportPath, [System.Text.Encoding]::UTF8)
    $reportObj = Convert-JsonSafe $text
    if ($null -eq $reportObj) {
        Write-Info "report written: $ReportPath"
        return
    }
    $summary = $reportObj.summary
    $runId = 'n/a'
    if ($null -ne $reportObj.runDetail -and $null -ne $reportObj.runDetail.run -and $null -ne $reportObj.runDetail.run.id) {
        $runId = [string]$reportObj.runDetail.run.id
    }
    function Fmt-Value($Value) {
        if ($null -eq $Value) { return 'n/a' }
        return [string]$Value
    }
    Write-Info ("run={0} status={1} gate={2} pass@1={3} pass@k={4} pass^k={5} coverage={6} safety={7} baselineRegression={8}" -f `
        $runId, (Fmt-Value $summary.status), (Fmt-Value $summary.gatePassed),
        (Fmt-Value $summary.passAt1), (Fmt-Value $summary.passAtK), (Fmt-Value $summary.passAtHatK),
        (Fmt-Value $summary.coverage), (Fmt-Value $summary.safetyViolations),
        (Fmt-Value $summary.baselineRegression))
    if ($null -ne $summary.reasons -and @($summary.reasons).Count -gt 0) {
        Write-Info ("gate reasons: " + ((@($summary.reasons) | ForEach-Object { [string]$_ }) -join '; '))
    }
    if ($null -ne $summary.regressions -and @($summary.regressions).Count -gt 0) {
        Write-Info ("baseline regressions: " + ((@($summary.regressions) | ForEach-Object { [string]$_ }) -join '; '))
    }
    if ($summary.timedOut -eq $true) { Write-Info 'timedOut: true' }
    Write-Info "report: $ReportPath"
}

Write-Info ("base-url={0} suite={1} epochs={2} failOnRegression={3} timeout={4}s" -f `
    $BaseUrl, $Suite, $Epochs, $failOnRegressionEffective, $TimeoutSeconds)

# ---------- 1. Login ----------
$session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
$loginBody = [ordered]@{ username = $Username; password = $Password } | ConvertTo-Json -Compress
$loginResp = Invoke-HttpJson -Method 'POST' -Uri "$BaseUrl/auth/login" -Body $loginBody -Session $session -TimeoutSec 60
if ($loginResp.StatusCode -lt 200 -or $loginResp.StatusCode -ge 300) {
    Fail ("login failed (HTTP {0}): {1}" -f $loginResp.StatusCode, $loginResp.Content)
}
Write-Info "logged in as $Username"

# ---------- 2. Choose baseline ----------
if ([string]::IsNullOrWhiteSpace($BaselineRunId)) {
    $runsResp = Invoke-HttpJson -Method 'GET' -Uri "$BaseUrl/eval/runs?limit=50&offset=0" -Session $session
    if ($runsResp.StatusCode -ne 200) {
        Fail ("GET /eval/runs failed (HTTP {0}): {1}" -f $runsResp.StatusCode, $runsResp.Content)
    }
    $runsParsed = Convert-JsonSafe $runsResp.Content
    $runs = @()
    if ($null -ne $runsParsed) { $runs = @($runsParsed) }
    foreach ($r in $runs) {
        if ($null -eq $r) { continue }
        $rid = [string]$r.id
        if ([string]::IsNullOrWhiteSpace($rid)) { continue }
        if ([string]$r.suiteId -ne $Suite) { continue }
        if ([string]$r.status -ne 'COMPLETED') { continue }
        $runName = [string]$r.name
        $trimmedName = $runName.Trim()
        if ($trimmedName.StartsWith('[CANARY]') -or $trimmedName.StartsWith('[CI]')) { continue }
        $BaselineRunId = $rid
        break
    }
    if (-not [string]::IsNullOrWhiteSpace($BaselineRunId)) {
        Write-Info "baseline auto-selected: $BaselineRunId"
    } else {
        Write-Info 'no eligible baseline (same suite, COMPLETED, non-[CANARY]/[CI]); starting without baseline'
    }
} else {
    Write-Info "using explicit baseline: $BaselineRunId"
}

# ---------- 3. Start run ----------
$runBody = [ordered]@{ suiteId = $Suite; epochs = $Epochs; name = $Name }
if (-not [string]::IsNullOrWhiteSpace($BaselineRunId)) {
    $runBody['baselineRunId'] = $BaselineRunId.Trim()
}
$startBody = $runBody | ConvertTo-Json -Compress
$startResp = Invoke-HttpJson -Method 'POST' -Uri "$BaseUrl/eval/runs" -Body $startBody -Session $session
if ($startResp.StatusCode -lt 200 -or $startResp.StatusCode -ge 300) {
    Fail ("POST /eval/runs failed (HTTP {0}): {1}" -f $startResp.StatusCode, $startResp.Content)
}
$startObj = Convert-JsonSafe $startResp.Content
$RunId = ''
if ($null -ne $startObj -and $null -ne $startObj.id) { $RunId = [string]$startObj.id }
if ([string]::IsNullOrWhiteSpace($RunId)) { Fail 'start run response did not contain a run id' }
Write-Info "started run $RunId ($Name)"

# Script-scope values used by Write-Report.
$script:RunId = $RunId
$script:Suite = $Suite
$script:RunTs = $RunTs
$script:ReportDirAbs = $ReportDirAbs

# ---------- 4. Poll to terminal status ----------
$startTs = Get-Date
$detail = $null
$status = ''
$timedOut = $false
while ($true) {
    $pollResp = Invoke-HttpJson -Method 'GET' -Uri "$BaseUrl/eval/runs/$RunId" -Session $session
    if ($pollResp.StatusCode -ne 200) {
        if ($null -ne $detail) {
            $rp = Write-Report -Detail $detail -TimedOut $false -ReportPath ''
            Show-Summary -ReportPath $rp
        }
        Fail ("GET /eval/runs/{0} failed (HTTP {1}): {2}" -f $RunId, $pollResp.StatusCode, $pollResp.Content)
    }
    $detail = Convert-JsonSafe $pollResp.Content
    $status = ''
    if ($null -ne $detail -and $null -ne $detail.run) { $status = [string]$detail.run.status }
    if ($status -eq 'COMPLETED' -or $status -eq 'FAILED' -or $status -eq 'CANCELLED') { break }
    if (((Get-Date) - $startTs).TotalSeconds -ge $TimeoutSeconds) {
        $timedOut = $true
        break
    }
    Start-Sleep -Seconds $PollSeconds
}

if ($timedOut) {
    Write-Host ("[eval-gate] ERROR: run {0} timed out after {1}s (last status: {2})" -f $RunId, $TimeoutSeconds, $status) -ForegroundColor Red
    $rp = Write-Report -Detail $detail -TimedOut $true -ReportPath ''
    Show-Summary -ReportPath $rp
    exit 2
}

# ---------- 5. Fetch final detail (with baseline when known) ----------
$qs = ''
if (-not [string]::IsNullOrWhiteSpace($BaselineRunId)) {
    $qs = '?baseline=' + [System.Uri]::EscapeDataString($BaselineRunId.Trim())
}
$finalResp = Invoke-HttpJson -Method 'GET' -Uri "$BaseUrl/eval/runs/$RunId$qs" -Session $session
if ($finalResp.StatusCode -ne 200) {
    Write-Host ("[eval-gate] ERROR: final GET /eval/runs/{0} returned HTTP {1}; using last polled detail" -f $RunId, $finalResp.StatusCode) -ForegroundColor Red
    $rp = Write-Report -Detail $detail -TimedOut $false -ReportPath ''
    Show-Summary -ReportPath $rp
    exit 1
}
$finalDetail = Convert-JsonSafe $finalResp.Content
if ($null -eq $finalDetail) {
    Write-Host "[eval-gate] ERROR: failed to parse final run detail; using last polled detail" -ForegroundColor Red
    $rp = Write-Report -Detail $detail -TimedOut $false -ReportPath ''
    Show-Summary -ReportPath $rp
    exit 1
}

$rp = Write-Report -Detail $finalDetail -TimedOut $false -ReportPath ''
Show-Summary -ReportPath $rp

# ---------- 6. Decision ----------
$reportObj = Convert-JsonSafe ([System.IO.File]::ReadAllText($rp, [System.Text.Encoding]::UTF8))
$summary = $null
if ($null -ne $reportObj) { $summary = $reportObj.summary }
$ok = $false
if ($null -ne $summary) {
    $gateOk = ($summary.gatePassed -eq $true)
    $statusOk = ([string]$summary.status -eq 'COMPLETED')
    $regressionBlock = $failOnRegressionEffective -and ($summary.baselineRegression -eq $true)
    $ok = $statusOk -and $gateOk -and (-not $regressionBlock)
}
if ($ok) {
    Write-Info 'RESULT: PASS'
    exit 0
}
Write-Host '[eval-gate] RESULT: FAIL' -ForegroundColor Red
exit 1
