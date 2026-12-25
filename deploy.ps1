#!/usr/bin/env pwsh
<#
.SYNOPSIS
One-click deploy for java-harness (Docker Compose): checks, snapshots, builds, starts,
waits for health, optional eval gate, release approval gate, versioned state and
automatic / manual image-level rollback.

.DESCRIPTION
Works with Windows PowerShell 5.1+ and PowerShell 7+.
Idempotent: safe to re-run for updates. See docs/deployment.md (section 6.6) for
release approval, state files and rollback limits. Output is ASCII only for
Windows PowerShell 5.1 compatibility.

.PARAMETER NoBuild
Skip `docker compose build` and reuse existing images.

.PARAMETER TimeoutSeconds
Timeout (seconds) for waiting until all services are healthy. Default: 300.

.PARAMETER BundledMysql
Use the optional bundled MySQL container (mysql + mysql-migrate) via
docker-compose.bundled-mysql.yml instead of a host MySQL at host.docker.internal:3306.

.PARAMETER EvalGate
After all health checks pass, run scripts/eval-gate.ps1 (default off). A failed or
timed-out gate fails the deploy with exit code 1 (and triggers auto-rollback by default).

.PARAMETER EvalSuite
Eval gate suite id. Default: conversation-understanding.

.PARAMETER EvalEpochs
Eval gate epochs per case. Default: 3.

.PARAMETER EvalBaseUrl
Eval gate API base URL. Default: $env:EVAL_BASE_URL or http://localhost:9081/api.

.PARAMETER EvalIgnoreRegression
Do not fail the deploy on baseline regression (gate failure still fails).

.PARAMETER EvalTimeoutSeconds
Eval gate overall timeout in seconds. Default: 1800.

.PARAMETER EvalReportDir
Directory for eval gate JSON reports. Default: eval-reports.

.PARAMETER RequireApproval
Require a non-empty approver name or approval id before any container/image change.
Otherwise refuse to deploy with a non-zero exit code.

.PARAMETER ApprovedBy
Approver name (or $env:DEPLOY_APPROVED_BY).

.PARAMETER ApprovalId
Approval ticket/id (or $env:DEPLOY_APPROVAL_ID / $env:RELEASE_APPROVAL_ID).

.PARAMETER NoAutoRollback
Do not automatically restore previous images on health/gate/compose failure.

.PARAMETER DryRun
Print planned snapshot/approval/deploy/rollback steps without modifying containers,
images or state files.

.PARAMETER Rollback
Restore the most recent rollback snapshot image pair (previous known-good);
image-level only, database data/migrations are not rolled back.
#>
#requires -Version 5.1
[CmdletBinding()]
param(
    [switch]$NoBuild,
    [int]$TimeoutSeconds = 300,
    [switch]$BundledMysql,
    [switch]$EvalGate,
    [string]$EvalSuite = 'conversation-understanding',
    [int]$EvalEpochs = 3,
    [string]$EvalBaseUrl = '',
    [switch]$EvalIgnoreRegression,
    [int]$EvalTimeoutSeconds = 1800,
    [string]$EvalReportDir = 'eval-reports',
    [switch]$RequireApproval,
    [string]$ApprovedBy = '',
    [string]$ApprovalId = '',
    [switch]$NoAutoRollback,
    [switch]$DryRun,
    [switch]$Rollback
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $Root

$ScriptVersion = 'deploy-v2'
$DeployFake = ($env:DEPLOY_FAKE -eq '1')
$StateDir = if ([string]::IsNullOrWhiteSpace($env:DEPLOY_STATE_DIR)) { Join-Path $Root '.deploy-state' } else { $env:DEPLOY_STATE_DIR }
$StateFile = Join-Path $StateDir 'state.json'
$BackendContainer = 'java-harness-backend'
$FrontendContainer = 'java-harness-frontend'
$BackendImageDefault = 'java-harness-backend:latest'
$FrontendImageDefault = 'java-harness-frontend:latest'
$BackendRollbackRepo = 'java-harness-backend'
$FrontendRollbackRepo = 'java-harness-frontend'
$Ts = if ([string]::IsNullOrWhiteSpace($env:DEPLOY_TIMESTAMP)) { (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmssZ') } else { $env:DEPLOY_TIMESTAMP }
$NowUtc = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
$script:EvalGatePassed = $null
$script:EvalGateExitCode = ''
$script:HealthFailureReason = ''
$script:SnapshotAvailable = $false

if ([string]::IsNullOrWhiteSpace($EvalBaseUrl)) {
    if (-not [string]::IsNullOrWhiteSpace($env:EVAL_BASE_URL)) { $EvalBaseUrl = $env:EVAL_BASE_URL }
    else { $EvalBaseUrl = 'http://localhost:9081/api' }
}

if ([string]::IsNullOrWhiteSpace($ApprovedBy) -and -not [string]::IsNullOrWhiteSpace($env:DEPLOY_APPROVED_BY)) {
    $ApprovedBy = $env:DEPLOY_APPROVED_BY
}
if ([string]::IsNullOrWhiteSpace($ApprovalId) -and -not [string]::IsNullOrWhiteSpace($env:DEPLOY_APPROVAL_ID)) {
    $ApprovalId = $env:DEPLOY_APPROVAL_ID
}
if ([string]::IsNullOrWhiteSpace($ApprovalId) -and -not [string]::IsNullOrWhiteSpace($env:RELEASE_APPROVAL_ID)) {
    $ApprovalId = $env:RELEASE_APPROVAL_ID
}
if ($null -eq $ApprovedBy) { $ApprovedBy = '' }
if ($null -eq $ApprovalId) { $ApprovalId = '' }
$ApprovedBy = $ApprovedBy.Trim()
$ApprovalId = $ApprovalId.Trim()

function Write-Info([string]$Message) {
    Write-Host "[deploy] $Message"
}

function Write-Warn([string]$Message) {
    Write-Host "[deploy] WARN: $Message" -ForegroundColor Yellow
}

function Fail([string]$Message) {
    Write-Host "[deploy] ERROR: $Message" -ForegroundColor Red
    exit 1
}

function Now-Utc {
    return (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
}

function Get-EnvValue([string]$Text, [string]$Name) {
    if ([string]::IsNullOrEmpty($Text)) { return '' }
    $pattern = '(?m)^[ \t]*' + [regex]::Escape($Name) + '=(.*)$'
    $m = [regex]::Match($Text, $pattern)
    if ($m.Success) { return $m.Groups[1].Value.Trim() }
    return ''
}

function Assert-ApprovalField([string]$Name, [string]$Value) {
    if ([string]::IsNullOrEmpty($Value)) { return }
    if ($Value.Length -gt 200) {
        Write-Host "[deploy] ERROR: $Name is too long (max 200 characters)" -ForegroundColor Red
        exit 1
    }
    if ($Value -match '[\x00-\x1F\x7F]') {
        Write-Host "[deploy] ERROR: $Name must not contain control characters or newlines" -ForegroundColor Red
        exit 1
    }
}

Assert-ApprovalField '--approved-by' $ApprovedBy
Assert-ApprovalField '--approval-id' $ApprovalId
if ($RequireApproval -and [string]::IsNullOrWhiteSpace($ApprovedBy) -and [string]::IsNullOrWhiteSpace($ApprovalId)) {
    Fail "--require-approval requires a non-empty approver or approval id (--approved-by <name>, --approval-id <id>, or env DEPLOY_APPROVAL_ID / RELEASE_APPROVAL_ID)"
}
if ($Rollback -and $EvalGate) {
    Fail "--rollback cannot be combined with --eval-gate (rollback never runs the eval gate)"
}

# ---------- State helpers (JSON state is written atomically after outcomes) ----------

function New-KnownGoodRecord {
    return [ordered]@{
        deployedAt = ''
        gitCommit = ''
        gitCommitShort = ''
        gitDirty = ''
        backendImageTag = ''
        backendImageId = ''
        backendVersionTag = ''
        frontendImageTag = ''
        frontendImageId = ''
        frontendVersionTag = ''
        approvalRequired = $false
        approvedBy = ''
        approvalId = ''
        evalGateEnabled = $false
        evalGatePassed = $null
        evalGateSuite = ''
    }
}

function New-PreviousRecord {
    return [ordered]@{
        prevDeployedAt = ''
        prevGitCommit = ''
        prevGitCommitShort = ''
        prevGitDirty = ''
        prevBackendImageTag = ''
        prevBackendImageId = ''
        prevBackendVersionTag = ''
        prevFrontendImageTag = ''
        prevFrontendImageId = ''
        prevFrontendVersionTag = ''
        prevApprovalRequired = $false
        prevApprovedBy = ''
        prevApprovalId = ''
        prevEvalGateEnabled = $false
        prevEvalGatePassed = $null
        prevEvalGateSuite = ''
    }
}

function New-SnapshotRecord {
    return [ordered]@{
        rollbackCapturedAt = ''
        rollbackGitCommit = ''
        rollbackGitCommitShort = ''
        rollbackBackendTag = ''
        rollbackBackendImageId = ''
        rollbackFrontendTag = ''
        rollbackFrontendImageId = ''
    }
}

function New-AttemptRecord {
    return [ordered]@{
        attemptStartedAt = ''
        attemptFinishedAt = ''
        attemptMode = ''
        attemptStatus = ''
        attemptGitCommit = ''
        attemptGitCommitShort = ''
        attemptFailureStage = ''
        attemptFailureReason = ''
        attemptFailureLog = ''
        attemptApprovalRequired = $false
        attemptApprovedBy = ''
        attemptApprovalId = ''
        attemptEvalGateEnabled = $false
        attemptEvalGatePassed = $null
        attemptEvalGateExitCode = ''
        attemptRolledBack = $false
        attemptRollbackSuccess = $false
        attemptRollbackMessage = ''
    }
}

$script:KnownGood = New-KnownGoodRecord
$script:PreviousKnownGood = New-PreviousRecord
$script:Snapshot = New-SnapshotRecord
$script:OldSnapshot = New-SnapshotRecord
$script:Attempt = New-AttemptRecord

$KnownToPrevFields = [ordered]@{
    prevDeployedAt = 'deployedAt'
    prevGitCommit = 'gitCommit'
    prevGitCommitShort = 'gitCommitShort'
    prevGitDirty = 'gitDirty'
    prevBackendImageTag = 'backendImageTag'
    prevBackendImageId = 'backendImageId'
    prevBackendVersionTag = 'backendVersionTag'
    prevFrontendImageTag = 'frontendImageTag'
    prevFrontendImageId = 'frontendImageId'
    prevFrontendVersionTag = 'frontendVersionTag'
    prevApprovalRequired = 'approvalRequired'
    prevApprovedBy = 'approvedBy'
    prevApprovalId = 'approvalId'
    prevEvalGateEnabled = 'evalGateEnabled'
    prevEvalGatePassed = 'evalGatePassed'
    prevEvalGateSuite = 'evalGateSuite'
}
$PrevToKnownFields = [ordered]@{}
foreach ($target in $KnownToPrevFields.Keys) {
    $PrevToKnownFields[$KnownToPrevFields[$target]] = $target
}

function Convert-KnownToPrevious($Known) {
    $prev = New-PreviousRecord
    foreach ($target in @($KnownToPrevFields.Keys)) {
        $source = $KnownToPrevFields[$target]
        $prev[$target] = $Known[$source]
    }
    return $prev
}

function Convert-PreviousToKnown($Previous) {
    $known = New-KnownGoodRecord
    foreach ($target in @($PrevToKnownFields.Keys)) {
        $source = $PrevToKnownFields[$target]
        $known[$target] = $Previous[$source]
    }
    return $known
}

function Copy-StateInto($Target, $Source) {
    if ($null -eq $Source) { return }
    foreach ($key in @($Target.Keys)) {
        if ($Source -is [System.Collections.IDictionary]) {
            if ($Source.Contains($key)) { $Target[$key] = $Source[$key] }
        } else {
            $prop = $Source.PSObject.Properties[$key]
            if ($null -ne $prop) {
                $Target[$key] = $prop.Value
            }
        }
    }
}

function Copy-SnapshotValues($Target, $Source) {
    foreach ($key in @($Target.Keys)) {
        $Target[$key] = $Source[$key]
    }
}

function Read-State {
    if (-not (Test-Path -LiteralPath $StateFile)) { return $null }
    try {
        $text = [System.IO.File]::ReadAllText($StateFile, [System.Text.Encoding]::UTF8)
        if ([string]::IsNullOrWhiteSpace($text)) { return $null }
        return ($text | ConvertFrom-Json)
    } catch {
        Write-Warn "failed to parse state file ${StateFile}: $($_.Exception.Message)"
        return $null
    }
}

function Load-State {
    $raw = Read-State
    if ($null -eq $raw) { return }
    Write-Info "Loaded previous deploy state: $StateFile"
    if ($null -ne $raw.knownGood) { Copy-StateInto $script:KnownGood $raw.knownGood }
    if ($null -ne $raw.previousKnownGood) { Copy-StateInto $script:PreviousKnownGood $raw.previousKnownGood }
    if ($null -ne $raw.rollbackSnapshot) {
        Copy-StateInto $script:Snapshot $raw.rollbackSnapshot
        Copy-SnapshotValues $script:OldSnapshot $script:Snapshot
    }
    if ($null -ne $raw.lastAttempt) { Copy-StateInto $script:Attempt $raw.lastAttempt }
    if (-not [string]::IsNullOrWhiteSpace([string]$script:Snapshot['rollbackBackendTag']) -and
        -not [string]::IsNullOrWhiteSpace([string]$script:Snapshot['rollbackFrontendTag'])) {
        $script:SnapshotAvailable = $true
    } else {
        $script:SnapshotAvailable = $false
    }
}

function Restore-OldSnapshotForState {
    $script:Snapshot = New-SnapshotRecord
    Copy-SnapshotValues $script:Snapshot $script:OldSnapshot
}

function Write-State {
    if ($DryRun) { return }
    if (-not (Test-Path -LiteralPath $StateDir)) {
        New-Item -ItemType Directory -Force -Path $StateDir | Out-Null
    }
    $doc = [ordered]@{
        scriptVersion = $ScriptVersion
        updatedAt = (Now-Utc)
        knownGood = $script:KnownGood
        previousKnownGood = $script:PreviousKnownGood
        lastAttempt = $script:Attempt
        rollbackSnapshot = $script:Snapshot
    }
    $json = $doc | ConvertTo-Json -Depth 10
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    $tmp = "$StateFile.tmp.$PID"
    [System.IO.File]::WriteAllText($tmp, $json + "`n", $utf8NoBom)
    Move-Item -LiteralPath $tmp -Destination $StateFile -Force
}

# ---------- 1. Prerequisite checks ----------
if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    Fail "Docker CLI not found. Install Docker Engine or Docker Desktop first."
}

& docker compose version *> $null
if ($LASTEXITCODE -ne 0) {
    Fail "Docker Compose v2 is required ('docker compose version' failed)."
}

if ($DryRun -or $DeployFake) {
    Write-Info "dry-run/fake mode: skipping Docker daemon reachability check"
} else {
    & docker info *> $null
    if ($LASTEXITCODE -ne 0) {
        Fail "Docker daemon is not reachable. Start Docker Desktop / dockerd, then re-run this script."
    }
}

# ---------- 2. .env bootstrap + LLM key check ----------
$envPath = Join-Path $Root '.env'
$envExamplePath = Join-Path $Root '.env.example'
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
if ($DryRun -or $DeployFake) {
    Write-Info "dry-run/fake mode: skipping .env bootstrap and API key presence requirement"
    if (Test-Path -LiteralPath $envPath) {
        $envText = [System.IO.File]::ReadAllText($envPath, [System.Text.Encoding]::UTF8)
    } else {
        $envText = ''
    }
} else {
    if (-not (Test-Path -LiteralPath $envExamplePath)) {
        Fail ".env.example not found in $Root"
    }
    if (-not (Test-Path -LiteralPath $envPath)) {
        Copy-Item -LiteralPath $envExamplePath -Destination $envPath
        Write-Info "Created .env from .env.example"
    }

    $envText = [System.IO.File]::ReadAllText($envPath, [System.Text.Encoding]::UTF8)

    $apiKey = Get-EnvValue $envText 'SPRING_AI_OPENAI_API_KEY'
    $envApiKey = $env:SPRING_AI_OPENAI_API_KEY
    if ([string]::IsNullOrWhiteSpace($apiKey) -and [string]::IsNullOrWhiteSpace($envApiKey)) {
        Write-Info "SPRING_AI_OPENAI_API_KEY is not configured in .env (or shell environment)."
        $interactive = $true
        try {
            if ([Console]::IsInputRedirected) { $interactive = $false }
        } catch {
            $interactive = $false
        }
        if ($interactive) {
            $entered = Read-Host "Enter SPRING_AI_OPENAI_API_KEY (DeepSeek API key, blank to abort)"
            if ([string]::IsNullOrWhiteSpace($entered)) {
                Fail "Set SPRING_AI_OPENAI_API_KEY in .env (e.g. sk-...) and re-run this script."
            }
            $entered = $entered.Trim()
            $lines = [regex]::Split($envText, "\r?\n")
            $found = $false
            for ($i = 0; $i -lt $lines.Length; $i++) {
                if ($lines[$i] -match '^\s*SPRING_AI_OPENAI_API_KEY=') {
                    $lines[$i] = 'SPRING_AI_OPENAI_API_KEY=' + $entered
                    $found = $true
                }
            }
            if (-not $found) {
                $newText = ($lines -join "`n")
                if ($newText.Length -gt 0 -and -not $newText.EndsWith("`n")) { $newText += "`n" }
                $newText += "SPRING_AI_OPENAI_API_KEY=" + $entered + "`n"
                [System.IO.File]::WriteAllText($envPath, $newText, $utf8NoBom)
            } else {
                [System.IO.File]::WriteAllText($envPath, ($lines -join "`n"), $utf8NoBom)
            }
            Write-Info "Saved SPRING_AI_OPENAI_API_KEY to .env"
            $envText = [System.IO.File]::ReadAllText($envPath, [System.Text.Encoding]::UTF8)
        } else {
            Fail "SPRING_AI_OPENAI_API_KEY is empty. Edit .env (SPRING_AI_OPENAI_API_KEY=sk-...) and re-run."
        }
    }
    if ([string]::IsNullOrWhiteSpace($apiKey) -and -not [string]::IsNullOrWhiteSpace($envApiKey)) {
        Write-Info "Using SPRING_AI_OPENAI_API_KEY from shell environment."
    }
}

$frontendPort = Get-EnvValue $envText 'FRONTEND_PORT'
if ([string]::IsNullOrWhiteSpace($frontendPort)) { $frontendPort = '8081' }
if (-not [string]::IsNullOrWhiteSpace($env:FRONTEND_PORT)) { $frontendPort = $env:FRONTEND_PORT }
$backendPort = Get-EnvValue $envText 'BACKEND_PORT'
if ([string]::IsNullOrWhiteSpace($backendPort)) { $backendPort = '9081' }
if (-not [string]::IsNullOrWhiteSpace($env:BACKEND_PORT)) { $backendPort = $env:BACKEND_PORT }

$mysqlHost = Get-EnvValue $envText 'MYSQL_HOST'
if ([string]::IsNullOrWhiteSpace($mysqlHost)) { $mysqlHost = 'host.docker.internal' }
if (-not [string]::IsNullOrWhiteSpace($env:MYSQL_HOST)) { $mysqlHost = $env:MYSQL_HOST }
$mysqlPort = Get-EnvValue $envText 'MYSQL_PORT'
if ([string]::IsNullOrWhiteSpace($mysqlPort)) { $mysqlPort = '3306' }
if (-not [string]::IsNullOrWhiteSpace($env:MYSQL_PORT)) { $mysqlPort = $env:MYSQL_PORT }

$logHostDir = Get-EnvValue $envText 'LOG_HOST_DIR'
if ([string]::IsNullOrWhiteSpace($logHostDir)) { $logHostDir = './logs' }
if (-not [string]::IsNullOrWhiteSpace($env:LOG_HOST_DIR)) { $logHostDir = $env:LOG_HOST_DIR }
$logHostDir = $logHostDir.Trim()
if ([System.IO.Path]::IsPathRooted($logHostDir)) {
    $logPath = $logHostDir
} else {
    $logPath = Join-Path $Root $logHostDir
}
if ($DryRun -or $DeployFake) {
    Write-Info "dry-run/fake mode: skipping host log directory creation/chown ($logPath)"
} else {
    if (-not (Test-Path -LiteralPath $logPath)) {
        New-Item -ItemType Directory -Force -Path $logPath | Out-Null
    }
    if ($PSVersionTable.PSVersion.Major -ge 6 -and -not $IsWindows) {
        $currentUid = (& id -u 2>$null | Select-Object -First 1)
        if ($currentUid -eq '0') {
            & chown -R 10001:10001 $logPath 2>$null
        } elseif ($currentUid -ne '10001') {
            $owner = (& stat -c '%u' $logPath 2>$null | Select-Object -First 1)
            if ($owner -ne '10001') {
                $chowned = $false
                if (Get-Command sudo -ErrorAction SilentlyContinue) {
                    & sudo -n chown -R 10001:10001 $logPath 2>$null
                    if ($LASTEXITCODE -eq 0) { $chowned = $true }
                }
                if (-not $chowned) {
                    & chmod o+wx $logPath 2>$null
                    Write-Info "Granted other-write on host log directory for container uid 10001 (chmod o+wx)."
                }
            }
        }
    }
}
Write-Info "Host log directory: $logPath"

# ---------- 3. Compose files + mode ----------
$composeArgs = @('compose', '-f', 'docker-compose.yml')
if ($BundledMysql) {
    $bundledComposeFile = 'docker-compose.bundled-mysql.yml'
    if (-not (Test-Path -LiteralPath (Join-Path $Root $bundledComposeFile))) {
        Fail "$bundledComposeFile not found in $Root"
    }
    $composeArgs += @('-f', $bundledComposeFile)
    Write-Info "MySQL mode: bundled container (mysql:3306; host port 127.0.0.1:3307)"
} else {
    Write-Info "MySQL mode: host MySQL at ${mysqlHost}:${mysqlPort}"
}

# ---------- 4. Validate compose config ----------
Write-Info "Validating docker compose configuration..."
& docker @composeArgs config -q
if ($LASTEXITCODE -ne 0) {
    Fail "docker compose config failed."
}

# ---------- 4.5 Git + previous state ----------
function Get-DockerText([string[]]$DockerArgs) {
    $oldEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & docker @DockerArgs 2>$null
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $oldEap
    }
    if ($code -ne 0) { return '' }
    $first = $out | Select-Object -First 1
    if ($null -eq $first) { return '' }
    return ([string]$first).Trim()
}

function Test-DockerImage([string]$Image) {
    $oldEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & docker image inspect $Image *> $null
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $oldEap
    }
    return ($code -eq 0)
}

function Get-GitText([string[]]$GitArgs) {
    $oldEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & git @GitArgs 2>$null
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $oldEap
    }
    if ($code -ne 0) { return '' }
    $first = $out | Select-Object -First 1
    if ($null -eq $first) { return '' }
    return ([string]$first).Trim()
}

$gitCommit = Get-GitText @('rev-parse', 'HEAD')
$gitShort = Get-GitText @('rev-parse', '--short', 'HEAD')
if ([string]::IsNullOrWhiteSpace($gitCommit)) {
    $gitCommit = 'unknown'
    $gitShort = 'unknown'
    $gitDirty = 'unknown'
} else {
    $dirtyOut = Get-GitText @('status', '--porcelain')
    if ([string]::IsNullOrWhiteSpace($dirtyOut)) { $gitDirty = 'false' } else { $gitDirty = 'true' }
}
Load-State

# ---------- Snapshot / health / gate / rollback helpers ----------
function Capture-Snapshot {
    $script:Snapshot['rollbackCapturedAt'] = $Ts
    if (-not [string]::IsNullOrWhiteSpace([string]$script:KnownGood['gitCommit']) -and [string]$script:KnownGood['gitCommit'] -ne 'unknown') {
        $script:Snapshot['rollbackGitCommit'] = [string]$script:KnownGood['gitCommit']
        $script:Snapshot['rollbackGitCommitShort'] = [string]$script:KnownGood['gitCommitShort']
    } else {
        $script:Snapshot['rollbackGitCommit'] = $gitCommit
        $script:Snapshot['rollbackGitCommitShort'] = $gitShort
    }
    $script:Snapshot['rollbackBackendTag'] = ''
    $script:Snapshot['rollbackBackendImageId'] = ''
    $script:Snapshot['rollbackFrontendTag'] = ''
    $script:Snapshot['rollbackFrontendImageId'] = ''
    $script:SnapshotAvailable = $false

    $bImageId = Get-DockerText @('inspect', '-f', '{{.Image}}', $BackendContainer)
    $fImageId = Get-DockerText @('inspect', '-f', '{{.Image}}', $FrontendContainer)
    if ([string]::IsNullOrWhiteSpace($bImageId)) {
        $bImageId = Get-DockerText @('image', 'inspect', '-f', '{{.Id}}', $BackendImageDefault)
    }
    if ([string]::IsNullOrWhiteSpace($fImageId)) {
        $fImageId = Get-DockerText @('image', 'inspect', '-f', '{{.Id}}', $FrontendImageDefault)
    }
    if ([string]::IsNullOrWhiteSpace($bImageId) -and -not [string]::IsNullOrWhiteSpace([string]$script:KnownGood['backendImageId'])) {
        $bImageId = [string]$script:KnownGood['backendImageId']
    }
    if ([string]::IsNullOrWhiteSpace($fImageId) -and -not [string]::IsNullOrWhiteSpace([string]$script:KnownGood['frontendImageId'])) {
        $fImageId = [string]$script:KnownGood['frontendImageId']
    }

    if ([string]::IsNullOrWhiteSpace($bImageId) -or [string]::IsNullOrWhiteSpace($fImageId)) {
        Write-Info "First deployment or previous image not found: skipping rollback snapshot (no rollback image will be available)."
        return
    }

    $bTag = "${BackendRollbackRepo}:rollback-$Ts"
    $fTag = "${FrontendRollbackRepo}:rollback-$Ts"
    $script:Snapshot['rollbackBackendTag'] = $bTag
    $script:Snapshot['rollbackFrontendTag'] = $fTag
    $script:Snapshot['rollbackBackendImageId'] = $bImageId
    $script:Snapshot['rollbackFrontendImageId'] = $fImageId

    if ($DryRun) {
        Write-Info "dry-run: would snapshot backend image $bImageId as $bTag"
        Write-Info "dry-run: would snapshot frontend image $fImageId as $fTag"
        $script:SnapshotAvailable = $true
        return
    }

    & docker tag $bImageId $bTag 2>&1 | Out-Host
    if ($LASTEXITCODE -eq 0) {
        Write-Info "Snapshot: backend image $bImageId -> $bTag"
    } else {
        Write-Warn "failed to tag previous backend image as $bTag; auto-rollback will be unavailable"
        $script:Snapshot['rollbackBackendTag'] = ''
        $script:Snapshot['rollbackBackendImageId'] = ''
    }
    & docker tag $fImageId $fTag 2>&1 | Out-Host
    if ($LASTEXITCODE -eq 0) {
        Write-Info "Snapshot: frontend image $fImageId -> $fTag"
    } else {
        Write-Warn "failed to tag previous frontend image as $fTag; auto-rollback will be unavailable"
        $script:Snapshot['rollbackFrontendTag'] = ''
        $script:Snapshot['rollbackFrontendImageId'] = ''
    }
    if (-not [string]::IsNullOrWhiteSpace([string]$script:Snapshot['rollbackBackendTag']) -and
        -not [string]::IsNullOrWhiteSpace([string]$script:Snapshot['rollbackFrontendTag'])) {
        $script:SnapshotAvailable = $true
    }
}

function Wait-ForHealth([int]$TimeoutSeconds) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    $lastReport = [DateTime]::MinValue
    $script:HealthFailureReason = ''
    Write-Info "Waiting for services to become healthy (timeout ${TimeoutSeconds}s)..."
    $services = @(
        @{ Display = 'postgres'; Name = 'java-harness-postgres' },
        @{ Display = 'redis';    Name = 'java-harness-redis' },
        @{ Display = 'backend';  Name = 'java-harness-backend' },
        @{ Display = 'frontend'; Name = 'java-harness-frontend' }
    )
    if ($BundledMysql) {
        $services = @(@{ Display = 'mysql'; Name = 'java-harness-mysql' }) + $services
    }
    $pollSeconds = 3
    if ($DeployFake) { $pollSeconds = 0 }
    while ($true) {
        $allOk = $true
        $statusParts = @()
        if ($BundledMysql) {
            $migrateState = Get-DockerText @('inspect', '-f', '{{.State.Status}} {{.State.ExitCode}}', 'java-harness-mysql-migrate')
            if ([string]::IsNullOrWhiteSpace($migrateState)) {
                $allOk = $false
                $statusParts += 'mysql-migrate=missing'
            } elseif ($migrateState -eq 'exited 0') {
                $statusParts += 'mysql-migrate=ok'
            } elseif ($migrateState -like 'exited *') {
                $script:HealthFailureReason = "mysql-migrate failed (state: $migrateState)"
                Write-Host "[deploy] ERROR: $($script:HealthFailureReason)" -ForegroundColor Red
                & docker @composeArgs logs --tail=80 mysql-migrate 2>&1 | Out-Host
                return $false
            } else {
                $allOk = $false
                $statusParts += "mysql-migrate=$migrateState"
            }
        }
        foreach ($svc in $services) {
            $health = Get-DockerText @('inspect', '-f', '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}', $svc.Name)
            if ([string]::IsNullOrWhiteSpace($health)) { $health = 'missing' } else { $health = $health.Trim() }
            if ($health -eq 'healthy') {
                $statusParts += "$($svc.Display)=healthy"
            } elseif ($health -eq 'unhealthy') {
                $script:HealthFailureReason = "$($svc.Display) is unhealthy"
                Write-Host "[deploy] ERROR: $($script:HealthFailureReason)" -ForegroundColor Red
                & docker @composeArgs ps 2>&1 | Out-Host
                & docker @composeArgs logs --tail=80 $svc.Display 2>&1 | Out-Host
                return $false
            } else {
                $allOk = $false
                $statusParts += "$($svc.Display)=$health"
            }
        }
        if ($allOk) {
            Write-Info "All containers are healthy."
            return $true
        }
        if ((Get-Date) -ge $deadline) {
            $script:HealthFailureReason = "Timed out waiting for services. Current status: $($statusParts -join ', ')"
            Write-Host "[deploy] ERROR: $($script:HealthFailureReason)" -ForegroundColor Red
            & docker @composeArgs ps 2>&1 | Out-Host
            & docker @composeArgs logs --tail=80 backend 2>&1 | Out-Host
            return $false
        }
        if (((Get-Date) - $lastReport).TotalSeconds -ge 15) {
            Write-Info ("Waiting... " + ($statusParts -join ', '))
            $lastReport = Get-Date
        }
        if ($pollSeconds -gt 0) { Start-Sleep -Seconds $pollSeconds }
    }
}

function Invoke-EvalGate {
    $gateScript = Join-Path $Root 'scripts/eval-gate.ps1'
    if (-not (Test-Path -LiteralPath $gateScript)) {
        Write-Host "[deploy] ERROR: scripts/eval-gate.ps1 not found in $Root" -ForegroundColor Red
        return $false
    }
    $evalUsername = $env:EVAL_USERNAME
    if ([string]::IsNullOrWhiteSpace($evalUsername)) { $evalUsername = Get-EnvValue $envText 'EVAL_USERNAME' }
    $evalPassword = $env:EVAL_PASSWORD
    if ([string]::IsNullOrWhiteSpace($evalPassword)) { $evalPassword = Get-EnvValue $envText 'EVAL_PASSWORD' }
    if (-not [string]::IsNullOrWhiteSpace($evalUsername)) { $env:EVAL_USERNAME = $evalUsername.Trim() }
    if (-not [string]::IsNullOrWhiteSpace($evalPassword)) { $env:EVAL_PASSWORD = $evalPassword.Trim() }

    $hostExe = $null
    try { $hostExe = (Get-Process -Id $PID).Path } catch { }
    if ([string]::IsNullOrWhiteSpace($hostExe)) {
        if ($PSVersionTable.PSVersion.Major -lt 6) { $hostExe = Join-Path $PSHOME 'powershell.exe' }
        else { $hostExe = Join-Path $PSHOME 'pwsh' }
    }
    if (-not (Test-Path -LiteralPath $hostExe)) {
        Write-Host "[deploy] ERROR: cannot locate PowerShell executable to run the evaluation gate" -ForegroundColor Red
        return $false
    }
    $gateArgs = @('-NoProfile')
    if ($PSVersionTable.PSVersion.Major -lt 6 -or $env:OS -eq 'Windows_NT') {
        $gateArgs += @('-ExecutionPolicy', 'Bypass')
    }
    $gateArgs += @(
        '-File', $gateScript,
        '-BaseUrl', $EvalBaseUrl,
        '-Suite', $EvalSuite,
        '-Epochs', [string]$EvalEpochs,
        '-TimeoutSeconds', [string]$EvalTimeoutSeconds,
        '-ReportDir', $EvalReportDir
    )
    if ($EvalIgnoreRegression) { $gateArgs += '-IgnoreRegression' }
    Write-Info "Running evaluation gate (suite $EvalSuite, epochs $EvalEpochs)..."
    & $hostExe @gateArgs 2>&1 | Out-Host
    $gateExit = $LASTEXITCODE
    $script:EvalGateExitCode = [string]$gateExit
    if ($gateExit -ne 0) {
        $script:EvalGatePassed = $false
        Write-Host ("[deploy] ERROR: eval gate failed (exit {0})" -f $gateExit) -ForegroundColor Red
        return $false
    }
    $script:EvalGatePassed = $true
    Write-Info "Evaluation gate passed."
    return $true
}

function Invoke-Rollback([string]$Mode) {
    $bTag = [string]$script:Snapshot['rollbackBackendTag']
    $fTag = [string]$script:Snapshot['rollbackFrontendTag']
    if ([string]::IsNullOrWhiteSpace($bTag) -or [string]::IsNullOrWhiteSpace($fTag)) {
        Write-Host "[deploy] ERROR: rollback snapshot unavailable (no previous backend/frontend image recorded)." -ForegroundColor Red
        return $false
    }
    if (-not (Test-DockerImage $bTag)) {
        Write-Host "[deploy] ERROR: rollback image not found: $bTag" -ForegroundColor Red
        return $false
    }
    if (-not (Test-DockerImage $fTag)) {
        Write-Host "[deploy] ERROR: rollback image not found: $fTag" -ForegroundColor Red
        return $false
    }
    Write-Info "Rolling back ($Mode) to previous images: backend=$bTag frontend=$fTag"
    Write-Info "NOTE: rollback is image-level only. Database volumes, data changes and DB migrations are NOT rolled back; review migrations manually."
    & docker tag $bTag $BackendImageDefault 2>&1 | Out-Host
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[deploy] ERROR: docker tag failed for $bTag" -ForegroundColor Red
        return $false
    }
    & docker tag $fTag $FrontendImageDefault 2>&1 | Out-Host
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[deploy] ERROR: docker tag failed for $fTag" -ForegroundColor Red
        return $false
    }
    $rollbackUpArgs = @($composeArgs) + @('up', '-d', '--no-build', '--remove-orphans')
    Write-Info ("Running: docker " + ($rollbackUpArgs -join ' ') + " (rollback)")
    & docker @rollbackUpArgs 2>&1 | Out-Host
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[deploy] ERROR: docker compose up (rollback) failed." -ForegroundColor Red
        return $false
    }
    if (-not (Wait-ForHealth $TimeoutSeconds)) {
        Write-Host "[deploy] ERROR: rollback health check failed: $($script:HealthFailureReason)" -ForegroundColor Red
        return $false
    }
    Write-Info "Rollback health check passed."
    return $true
}

function Save-FailureLog([string]$Stage, [string]$Reason) {
    if ($DryRun) { return }
    $logDir = Join-Path $StateDir 'logs'
    if (-not (Test-Path -LiteralPath $logDir)) {
        New-Item -ItemType Directory -Force -Path $logDir | Out-Null
    }
    $logFile = Join-Path $logDir "${Ts}-failed-$Stage.log"
    $sb = New-Object System.Text.StringBuilder
    [void]$sb.AppendLine("[deploy] failure stage=$Stage reason=$Reason")
    [void]$sb.AppendLine('--- container status/exit codes ---')
    $oldEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        foreach ($c in @($BackendContainer, $FrontendContainer)) {
            $line = & docker inspect -f '{{.Name}} status={{.State.Status}} exit={{.State.ExitCode}} health={{if .State.Health}}{{.State.Health.Status}}{{else}}n/a{{end}}' $c 2>&1 | Select-Object -First 1
            [void]$sb.AppendLine([string]$line)
        }
        [void]$sb.AppendLine('--- docker compose ps ---')
        [void]$sb.AppendLine(((& docker @composeArgs ps 2>&1) | Out-String))
        [void]$sb.AppendLine('--- backend logs ---')
        [void]$sb.AppendLine(((& docker @composeArgs logs --tail=120 backend 2>&1) | Out-String))
        [void]$sb.AppendLine('--- frontend logs ---')
        [void]$sb.AppendLine(((& docker @composeArgs logs --tail=120 frontend 2>&1) | Out-String))
    } finally {
        $ErrorActionPreference = $oldEap
    }
    [System.IO.File]::WriteAllText($logFile, $sb.ToString(), $newUtf8NoBom)
    $script:Attempt['attemptFailureLog'] = $logFile
    Write-Info "Preserved failed container status/exit codes/logs: $logFile"
}

function Invoke-HandleDeployFailure([string]$Stage, [string]$Reason) {
    if ([string]::IsNullOrWhiteSpace([string]$script:Attempt['attemptStartedAt'])) {
        $script:Attempt['attemptStartedAt'] = $NowUtc
    }
    $script:Attempt['attemptFinishedAt'] = (Now-Utc)
    $script:Attempt['attemptMode'] = 'deploy'
    $script:Attempt['attemptStatus'] = 'failed'
    $script:Attempt['attemptGitCommit'] = $gitCommit
    $script:Attempt['attemptGitCommitShort'] = $gitShort
    $script:Attempt['attemptFailureStage'] = $Stage
    $script:Attempt['attemptFailureReason'] = $Reason
    $script:Attempt['attemptFailureLog'] = ''
    $script:Attempt['attemptApprovalRequired'] = [bool]$RequireApproval
    $script:Attempt['attemptApprovedBy'] = $ApprovedBy
    $script:Attempt['attemptApprovalId'] = $ApprovalId
    $script:Attempt['attemptEvalGateEnabled'] = [bool]$EvalGate
    $script:Attempt['attemptEvalGatePassed'] = $script:EvalGatePassed
    $script:Attempt['attemptEvalGateExitCode'] = $script:EvalGateExitCode
    $script:Attempt['attemptRolledBack'] = $false
    $script:Attempt['attemptRollbackSuccess'] = $false
    $script:Attempt['attemptRollbackMessage'] = ''

    Save-FailureLog $Stage $Reason

    $freshSnapshot = $script:SnapshotAvailable
    if ($NoAutoRollback) {
        $script:Attempt['attemptRollbackMessage'] = 'auto-rollback disabled by --no-auto-rollback; new containers may still be running'
        Write-Warn "Auto-rollback disabled (--no-auto-rollback); containers left as-is."
    } elseif ($freshSnapshot) {
        $script:Attempt['attemptRolledBack'] = $true
        Write-Info "Deployment failed at ${Stage}; attempting automatic rollback to previous known-good images..."
        if (Invoke-Rollback 'auto') {
            $script:Attempt['attemptRollbackSuccess'] = $true
            $script:Attempt['attemptStatus'] = 'rolled-back'
            $bTag = [string]$script:Snapshot['rollbackBackendTag']
            $fTag = [string]$script:Snapshot['rollbackFrontendTag']
            $script:Attempt['attemptRollbackMessage'] = "rolled back to previous known-good images ($bTag, $fTag); health check passed; image-level rollback only (DB/data/migrations NOT rolled back)"
            Write-Host "[deploy] ERROR: deployment failed ($Reason); ROLLED BACK to previous known-good images and rollback health check passed; exiting non-zero." -ForegroundColor Red
        } else {
            $script:Attempt['attemptRollbackSuccess'] = $false
            $script:Attempt['attemptStatus'] = 'rollback-failed'
            $script:Attempt['attemptRollbackMessage'] = 'automatic rollback attempted but failed; services may be unhealthy and require manual intervention'
            Write-Host "[deploy] ERROR: deployment failed ($Reason) AND automatic rollback failed; run --rollback manually and inspect logs." -ForegroundColor Red
        }
    } else {
        $script:Attempt['attemptRollbackMessage'] = 'no rollback snapshot available (first deploy or snapshot failed)'
        Write-Info "ERROR: no rollback snapshot available; cannot auto-rollback."
    }

    if (-not $freshSnapshot) { Restore-OldSnapshotForState }
    Write-State
}

$newUtf8NoBom = New-Object System.Text.UTF8Encoding($false)

# ---------- 5. Manual rollback entry (--rollback) ----------
if ($Rollback) {
    $bTag = [string]$script:Snapshot['rollbackBackendTag']
    $fTag = [string]$script:Snapshot['rollbackFrontendTag']
    if (-not $script:SnapshotAvailable -or [string]::IsNullOrWhiteSpace($bTag) -or [string]::IsNullOrWhiteSpace($fTag)) {
        Fail "No rollback snapshot found in ${StateFile}; cannot --rollback. Deploy once with an existing known-good image first."
    }
    Write-Info "Manual rollback requested: backend=$bTag frontend=$fTag"
    Write-Info "NOTE: rollback is image-level only; database volumes/data/migrations are NOT rolled back."
    if ($DryRun) {
        if (-not [string]::IsNullOrWhiteSpace($ApprovedBy) -or -not [string]::IsNullOrWhiteSpace($ApprovalId)) {
            Write-Info ("dry-run: approval required={0} approvedBy={1} approvalId={2}" -f $RequireApproval, $(if ([string]::IsNullOrWhiteSpace($ApprovedBy)) { '<none>' } else { $ApprovedBy }), $(if ([string]::IsNullOrWhiteSpace($ApprovalId)) { '<none>' } else { $ApprovalId }))
        }
        if (-not (Test-DockerImage $bTag)) { Fail "rollback image not found: $bTag" }
        if (-not (Test-DockerImage $fTag)) { Fail "rollback image not found: $fTag" }
        Write-Info "dry-run: would run: docker tag $bTag $BackendImageDefault"
        Write-Info "dry-run: would run: docker tag $fTag $FrontendImageDefault"
        Write-Info ("dry-run: would run: docker " + ($composeArgs -join ' ') + " up -d --no-build --remove-orphans")
        Write-Info "dry-run: would wait for health (timeout ${TimeoutSeconds}s)"
        Write-Info "dry-run: would update $StateFile (lastAttempt mode=rollback)"
        Write-Info "dry-run complete: no containers, images, or state files were modified."
        exit 0
    }

    $script:Attempt['attemptStartedAt'] = (Now-Utc)
    $script:Attempt['attemptMode'] = 'rollback'
    $script:Attempt['attemptStatus'] = 'in-progress'
    $script:Attempt['attemptGitCommit'] = $gitCommit
    $script:Attempt['attemptGitCommitShort'] = $gitShort
    $script:Attempt['attemptFailureStage'] = ''
    $script:Attempt['attemptFailureReason'] = ''
    $script:Attempt['attemptFailureLog'] = ''
    $script:Attempt['attemptApprovalRequired'] = [bool]$RequireApproval
    $script:Attempt['attemptApprovedBy'] = $ApprovedBy
    $script:Attempt['attemptApprovalId'] = $ApprovalId
    $script:Attempt['attemptEvalGateEnabled'] = $false
    $script:Attempt['attemptEvalGatePassed'] = $null
    $script:Attempt['attemptEvalGateExitCode'] = ''
    $script:Attempt['attemptRolledBack'] = $true
    $script:Attempt['attemptRollbackSuccess'] = $false
    $script:Attempt['attemptRollbackMessage'] = ''

    if (Invoke-Rollback 'manual') {
        $script:Attempt['attemptFinishedAt'] = (Now-Utc)
        $script:Attempt['attemptStatus'] = 'rolled-back'
        $script:Attempt['attemptRollbackSuccess'] = $true
        $script:Attempt['attemptRollbackMessage'] = "manual rollback restored previous known-good images ($bTag, $fTag); health check passed; image-level rollback only (DB/data/migrations NOT rolled back)"

        $restore = Convert-PreviousToKnown $script:PreviousKnownGood
        $previousAfter = Convert-KnownToPrevious $script:KnownGood
        $script:PreviousKnownGood = $previousAfter
        $hasRestore = (-not [string]::IsNullOrWhiteSpace([string]$restore['deployedAt'])) -or (-not [string]::IsNullOrWhiteSpace([string]$restore['gitCommit'])) -or (-not [string]::IsNullOrWhiteSpace([string]$restore['backendImageId']))
        if ($hasRestore) {
            $script:KnownGood = $restore
        } else {
            $script:KnownGood['deployedAt'] = if ([string]::IsNullOrWhiteSpace([string]$script:Snapshot['rollbackCapturedAt'])) { (Now-Utc) } else { [string]$script:Snapshot['rollbackCapturedAt'] }
            $script:KnownGood['gitCommit'] = [string]$script:Snapshot['rollbackGitCommit']
            $script:KnownGood['gitCommitShort'] = [string]$script:Snapshot['rollbackGitCommitShort']
            $script:KnownGood['gitDirty'] = 'unknown'
            $script:KnownGood['backendImageTag'] = $BackendImageDefault
            $script:KnownGood['backendImageId'] = [string]$script:Snapshot['rollbackBackendImageId']
            $script:KnownGood['backendVersionTag'] = ''
            $script:KnownGood['frontendImageTag'] = $FrontendImageDefault
            $script:KnownGood['frontendImageId'] = [string]$script:Snapshot['rollbackFrontendImageId']
            $script:KnownGood['frontendVersionTag'] = ''
            $script:KnownGood['approvalRequired'] = [bool]$RequireApproval
            $script:KnownGood['approvedBy'] = $ApprovedBy
            $script:KnownGood['approvalId'] = $ApprovalId
            $script:KnownGood['evalGateEnabled'] = $false
            $script:KnownGood['evalGatePassed'] = $null
            $script:KnownGood['evalGateSuite'] = ''
        }
        Write-State
        Write-Host ""
        Write-Host "Rollback completed successfully (image-level only; database was not rolled back)." -ForegroundColor Green
        Write-Host "  Restored images: backend=$bTag frontend=$fTag"
        Write-Host "  Deploy state:    $StateFile"
        Write-Host "  Frontend (UI):   http://localhost:$frontendPort"
        Write-Host "  Backend health:  http://127.0.0.1:$backendPort/actuator/health"
        exit 0
    } else {
        $script:Attempt['attemptFinishedAt'] = (Now-Utc)
        $script:Attempt['attemptStatus'] = 'rollback-failed'
        $script:Attempt['attemptRollbackSuccess'] = $false
        $script:Attempt['attemptRollbackMessage'] = 'manual rollback failed; services may be unhealthy; inspect logs and retry when Docker is healthy'
        Write-State
        Write-Host "[deploy] ERROR: manual rollback failed; services may be unhealthy. Inspect logs and retry." -ForegroundColor Red
        exit 1
    }
}

# ---------- 6. Dry-run: print plan without modifying anything ----------
if ($DryRun) {
    Write-Info "=== DRY RUN: no containers, images, or state files will be modified ==="
    Write-Info "scriptVersion=$ScriptVersion timestamp=$Ts"
    $approveByText = if ([string]::IsNullOrWhiteSpace($ApprovedBy)) { '<none>' } else { $ApprovedBy }
    $approvalIdText = if ([string]::IsNullOrWhiteSpace($ApprovalId)) { '<none>' } else { $ApprovalId }
    Write-Info ("approval: required={0} approvedBy={1} approvalId={2}" -f $RequireApproval, $approveByText, $approvalIdText)
    Write-Info "git: commit=$gitCommit short=$gitShort dirty=$gitDirty"
    Capture-Snapshot
    $bTagText = [string]$script:Snapshot['rollbackBackendTag']
    $fTagText = [string]$script:Snapshot['rollbackFrontendTag']
    if ($script:SnapshotAvailable) {
        Write-Info "rollback snapshot plan: backend=$bTagText frontend=$fTagText"
        if ($NoAutoRollback) { Write-Info "auto-rollback on failure: disabled (--no-auto-rollback)" }
        else { Write-Info "auto-rollback on failure: enabled (uses snapshot above)" }
    } else {
        Write-Info "rollback snapshot plan: none (first deployment or previous image not found)"
        Write-Info "auto-rollback on failure: unavailable (no snapshot)"
    }
    if ($NoBuild) {
        Write-Info ("dry-run: would run: docker " + ($composeArgs -join ' ') + " up -d --remove-orphans")
    } else {
        Write-Info ("dry-run: would run: docker " + ($composeArgs -join ' ') + " up -d --remove-orphans --build")
    }
    Write-Info "dry-run: would wait for health (timeout ${TimeoutSeconds}s)"
    if ($EvalGate) {
        $rbMode = if ($NoAutoRollback) { 'disabled' } else { 'enabled' }
        Write-Info "dry-run: would run eval gate (suite=$EvalSuite, epochs=$EvalEpochs, base-url=$EvalBaseUrl, report-dir=$EvalReportDir); on failure auto-rollback=$rbMode"
    } else {
        Write-Info "dry-run: eval gate disabled"
    }
    Write-Info "dry-run: would tag successful images with version suffix '$gitShort' (or timestamp if git unavailable)"
    Write-Info "dry-run: would write deploy state to $StateFile (knownGood updated only on success; failure records lastAttempt)"
    if ([string]::IsNullOrWhiteSpace($bTagText)) { $bTagText = '<none>' }
    if ([string]::IsNullOrWhiteSpace($fTagText)) { $fTagText = '<none>' }
    Write-Info "dry-run: manual rollback entry would restore $bTagText / $fTagText with image-level rollback only"
    Write-Info "dry-run complete: no containers, images, or state files were modified."
    exit 0
}

# ---------- 7. Real/fake deploy: snapshot then build + start ----------
$NowUtc = (Now-Utc)
$script:Attempt['attemptStartedAt'] = $NowUtc
Capture-Snapshot
if ($RequireApproval) {
    $approveByText = if ([string]::IsNullOrWhiteSpace($ApprovedBy)) { '<none>' } else { $ApprovedBy }
    $approvalIdText = if ([string]::IsNullOrWhiteSpace($ApprovalId)) { '<none>' } else { $ApprovalId }
    Write-Info "Approval gate satisfied: approvedBy=$approveByText approvalId=$approvalIdText"
} elseif (-not [string]::IsNullOrWhiteSpace($ApprovedBy) -or -not [string]::IsNullOrWhiteSpace($ApprovalId)) {
    $approveByText = if ([string]::IsNullOrWhiteSpace($ApprovedBy)) { '<none>' } else { $ApprovedBy }
    $approvalIdText = if ([string]::IsNullOrWhiteSpace($ApprovalId)) { '<none>' } else { $ApprovalId }
    Write-Info "Approval info: approvedBy=$approveByText approvalId=$approvalIdText"
}

$upArgs = @($composeArgs) + @('up', '-d', '--remove-orphans')
if (-not $NoBuild) { $upArgs += '--build' }
Write-Info ("Running: docker " + ($upArgs -join ' '))
$oldEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    & docker @upArgs
    $upExit = $LASTEXITCODE
} finally {
    $ErrorActionPreference = $oldEap
}
if ($upExit -ne 0) {
    Invoke-HandleDeployFailure 'compose-up' "docker compose up failed (exit $upExit)"
    exit 1
}

# ---------- 8. Wait for health ----------
if (-not (Wait-ForHealth $TimeoutSeconds)) {
    Invoke-HandleDeployFailure 'health' $script:HealthFailureReason
    exit 1
}

# ---------- 6.5 Optional evaluation gate (after health, before success summary) ----------
if ($EvalGate) {
    if (-not (Invoke-EvalGate)) {
        $gateExitText = if ([string]::IsNullOrWhiteSpace($script:EvalGateExitCode)) { 'unknown' } else { $script:EvalGateExitCode }
        Invoke-HandleDeployFailure 'eval-gate' "eval gate failed (exit $gateExitText)"
        exit 1
    }
}

# ---------- 9. Success: version tags + state update ----------
$newBackendId = Get-DockerText @('inspect', '-f', '{{.Image}}', $BackendContainer)
$newBackendName = Get-DockerText @('inspect', '-f', '{{.Config.Image}}', $BackendContainer)
$newFrontendId = Get-DockerText @('inspect', '-f', '{{.Image}}', $FrontendContainer)
$newFrontendName = Get-DockerText @('inspect', '-f', '{{.Config.Image}}', $FrontendContainer)
if ([string]::IsNullOrWhiteSpace($newBackendName)) { $newBackendName = $BackendImageDefault }
if ([string]::IsNullOrWhiteSpace($newFrontendName)) { $newFrontendName = $FrontendImageDefault }

$versionSuffix = $gitShort
if ([string]::IsNullOrWhiteSpace($versionSuffix) -or $versionSuffix -eq 'unknown') { $versionSuffix = $Ts }
$newBackendVersionTag = "${BackendRollbackRepo}:$versionSuffix"
$newFrontendVersionTag = "${FrontendRollbackRepo}:$versionSuffix"
if (-not [string]::IsNullOrWhiteSpace($newBackendId)) {
    & docker tag $newBackendId $newBackendVersionTag
    if ($LASTEXITCODE -eq 0) {
        Write-Info "Versioned new backend image as $newBackendVersionTag"
    } else {
        Write-Warn "failed to tag new backend image as $newBackendVersionTag; version tag not recorded"
        $newBackendVersionTag = ''
    }
} else {
    Write-Warn "could not inspect new backend container image id; version tag skipped"
    $newBackendVersionTag = ''
}
if (-not [string]::IsNullOrWhiteSpace($newFrontendId)) {
    & docker tag $newFrontendId $newFrontendVersionTag
    if ($LASTEXITCODE -eq 0) {
        Write-Info "Versioned new frontend image as $newFrontendVersionTag"
    } else {
        Write-Warn "failed to tag new frontend image as $newFrontendVersionTag; version tag not recorded"
        $newFrontendVersionTag = ''
    }
} else {
    Write-Warn "could not inspect new frontend container image id; version tag skipped"
    $newFrontendVersionTag = ''
}

# previousKnownGood = old knownGood (before overwriting)
$script:PreviousKnownGood = Convert-KnownToPrevious $script:KnownGood

$script:KnownGood['deployedAt'] = (Now-Utc)
$script:KnownGood['gitCommit'] = $gitCommit
$script:KnownGood['gitCommitShort'] = $gitShort
$script:KnownGood['gitDirty'] = $gitDirty
$script:KnownGood['backendImageTag'] = $newBackendName
$script:KnownGood['backendImageId'] = $newBackendId
$script:KnownGood['backendVersionTag'] = $newBackendVersionTag
$script:KnownGood['frontendImageTag'] = $newFrontendName
$script:KnownGood['frontendImageId'] = $newFrontendId
$script:KnownGood['frontendVersionTag'] = $newFrontendVersionTag
$script:KnownGood['approvalRequired'] = [bool]$RequireApproval
$script:KnownGood['approvedBy'] = $ApprovedBy
$script:KnownGood['approvalId'] = $ApprovalId
$script:KnownGood['evalGateEnabled'] = [bool]$EvalGate
if ($EvalGate) {
    $script:KnownGood['evalGatePassed'] = $script:EvalGatePassed
    $script:KnownGood['evalGateSuite'] = $EvalSuite
} else {
    $script:KnownGood['evalGatePassed'] = $null
    $script:KnownGood['evalGateSuite'] = ''
}

$script:Attempt['attemptFinishedAt'] = (Now-Utc)
$script:Attempt['attemptMode'] = 'deploy'
$script:Attempt['attemptStatus'] = 'success'
$script:Attempt['attemptGitCommit'] = $gitCommit
$script:Attempt['attemptGitCommitShort'] = $gitShort
$script:Attempt['attemptFailureStage'] = ''
$script:Attempt['attemptFailureReason'] = ''
$script:Attempt['attemptFailureLog'] = ''
$script:Attempt['attemptApprovalRequired'] = [bool]$RequireApproval
$script:Attempt['attemptApprovedBy'] = $ApprovedBy
$script:Attempt['attemptApprovalId'] = $ApprovalId
$script:Attempt['attemptEvalGateEnabled'] = [bool]$EvalGate
$script:Attempt['attemptEvalGatePassed'] = $script:KnownGood['evalGatePassed']
$script:Attempt['attemptEvalGateExitCode'] = $script:EvalGateExitCode
$script:Attempt['attemptRolledBack'] = $false
$script:Attempt['attemptRollbackSuccess'] = $false
$script:Attempt['attemptRollbackMessage'] = ''
if (-not $script:SnapshotAvailable) { Restore-OldSnapshotForState }
Write-State

# ---------- 10. Summary ----------
$composeCmd = 'docker compose'
if ($BundledMysql) {
    $composeCmd = 'docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml'
}
Write-Host ""
Write-Host "Deployment completed successfully." -ForegroundColor Green
Write-Host "  Frontend (UI):   http://localhost:$frontendPort"
Write-Host "  Backend health:  http://127.0.0.1:$backendPort/actuator/health"
Write-Host "  Default login:   admin / admin123 (change it after first login)"
Write-Host ("  Logs (host):     " + (Join-Path $logPath 'uct8086-ai.log'))
Write-Host "  Logs (docker):   $composeCmd logs -f backend"
Write-Host "  Stop:            $composeCmd down"
if ($BundledMysql) {
    Write-Host "  Reset data:      $composeCmd down -v   (deletes bundled MySQL/PostgreSQL/Redis volumes)"
} else {
    Write-Host "  Reset data:      $composeCmd down -v   (deletes PostgreSQL/Redis volumes; host MySQL untouched)"
}
Write-Host "  Deploy state:    $StateFile"
if (-not [string]::IsNullOrWhiteSpace($newBackendVersionTag) -or -not [string]::IsNullOrWhiteSpace($newFrontendVersionTag)) {
    $bt = if ([string]::IsNullOrWhiteSpace($newBackendVersionTag)) { '-' } else { $newBackendVersionTag }
    $ft = if ([string]::IsNullOrWhiteSpace($newFrontendVersionTag)) { '-' } else { $newFrontendVersionTag }
    Write-Host "  Image tags:      $bt / $ft"
}
$snapB = [string]$script:Snapshot['rollbackBackendTag']
$snapF = [string]$script:Snapshot['rollbackFrontendTag']
if (-not [string]::IsNullOrWhiteSpace($snapB) -and -not [string]::IsNullOrWhiteSpace($snapF)) {
    Write-Host "  Rollback images: $snapB / $snapF"
}
Write-Host "  Rollback:        .\deploy.ps1 -Rollback   (image-level only; DB/data/migrations NOT rolled back)"
Write-Host "  Docs:            docs/deployment.md"
