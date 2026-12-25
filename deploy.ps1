#!/usr/bin/env pwsh
<#
.SYNOPSIS
One-click deploy for java-harness (Docker Compose): checks, builds, starts and waits for health.

.DESCRIPTION
Works with Windows PowerShell 5.1+ and PowerShell 7+.
Idempotent: safe to re-run for updates. See docs/deployment.md for details.

.PARAMETER NoBuild
Skip `docker compose build` and reuse existing images.

.PARAMETER TimeoutSeconds
Timeout (seconds) for waiting until all services are healthy. Default: 300.

.PARAMETER BundledMysql
Use the optional bundled MySQL container (mysql + mysql-migrate) via
docker-compose.bundled-mysql.yml instead of a host MySQL at host.docker.internal:3306.

.PARAMETER EvalGate
After all health checks pass, run scripts/eval-gate.ps1 (default off). A failed or
timed-out gate fails the deploy with exit code 1. Credentials come from the
EVAL_USERNAME / EVAL_PASSWORD environment variables (or .env) with eval-gate defaults.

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
    [string]$EvalReportDir = 'eval-reports'
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $Root

if ([string]::IsNullOrWhiteSpace($EvalBaseUrl)) {
    if (-not [string]::IsNullOrWhiteSpace($env:EVAL_BASE_URL)) { $EvalBaseUrl = $env:EVAL_BASE_URL }
    else { $EvalBaseUrl = 'http://localhost:9081/api' }
}

function Write-Info([string]$Message) {
    Write-Host "[deploy] $Message"
}

function Fail([string]$Message) {
    Write-Host "[deploy] ERROR: $Message" -ForegroundColor Red
    exit 1
}

function Get-EnvValue([string]$Text, [string]$Name) {
    $pattern = '(?m)^[ \t]*' + [regex]::Escape($Name) + '=(.*)$'
    $m = [regex]::Match($Text, $pattern)
    if ($m.Success) { return $m.Groups[1].Value.Trim() }
    return ''
}

# ---------- 1. Prerequisite checks ----------
if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    Fail "Docker CLI not found. Install Docker Engine or Docker Desktop first."
}

& docker compose version *> $null
if ($LASTEXITCODE -ne 0) {
    Fail "Docker Compose v2 is required ('docker compose version' failed)."
}

& docker info *> $null
if ($LASTEXITCODE -ne 0) {
    Fail "Docker daemon is not reachable. Start Docker Desktop / dockerd, then re-run this script."
}

# ---------- 2. .env bootstrap + LLM key check ----------
$envPath = Join-Path $Root '.env'
$envExamplePath = Join-Path $Root '.env.example'
if (-not (Test-Path -LiteralPath $envExamplePath)) {
    Fail ".env.example not found in $Root"
}
if (-not (Test-Path -LiteralPath $envPath)) {
    Copy-Item -LiteralPath $envExamplePath -Destination $envPath
    Write-Info "Created .env from .env.example"
}

$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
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

$frontendPort = Get-EnvValue $envText 'FRONTEND_PORT'
if ([string]::IsNullOrWhiteSpace($frontendPort)) { $frontendPort = '8081' }
if (-not [string]::IsNullOrWhiteSpace($env:FRONTEND_PORT)) { $frontendPort = $env:FRONTEND_PORT }
$backendPort = Get-EnvValue $envText 'BACKEND_PORT'
if ([string]::IsNullOrWhiteSpace($backendPort)) { $backendPort = '9081' }
if (-not [string]::IsNullOrWhiteSpace($env:BACKEND_PORT)) { $backendPort = $env:BACKEND_PORT }

# MySQL connection info (default: host MySQL; bundled override connects to the mysql container)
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
if (-not (Test-Path -LiteralPath $logPath)) {
    New-Item -ItemType Directory -Force -Path $logPath | Out-Null
}
# The backend container runs as uid/gid 10001. On Linux (PowerShell 7+), try to
# fix host log directory ownership; otherwise print a manual chown hint.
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
                # Cannot chown without root: let container uid 10001 write into the directory.
                & chmod o+wx $logPath 2>$null
                Write-Info "Granted other-write on host log directory for container uid 10001 (chmod o+wx)."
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

# ---------- 5. Build + start (idempotent) ----------
$upArgs = @($composeArgs) + @('up', '-d', '--remove-orphans')
if (-not $NoBuild) { $upArgs += '--build' }
Write-Info ("Running: docker " + ($upArgs -join ' '))
& docker @upArgs
if ($LASTEXITCODE -ne 0) {
    Fail "docker compose up failed."
}

# ---------- 6. Wait for health ----------
$services = @(
    @{ Display = 'postgres'; Name = 'java-harness-postgres' },
    @{ Display = 'redis';    Name = 'java-harness-redis' },
    @{ Display = 'backend';  Name = 'java-harness-backend' },
    @{ Display = 'frontend'; Name = 'java-harness-frontend' }
)
if ($BundledMysql) {
    $services = @(@{ Display = 'mysql'; Name = 'java-harness-mysql' }) + $services
}
$migrateContainer = 'java-harness-mysql-migrate'
$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
$lastReport = [DateTime]::MinValue

Write-Info "Waiting for services to become healthy (timeout ${TimeoutSeconds}s)..."
while ($true) {
    $allOk = $true
    $statusParts = @()

    if ($BundledMysql) {
        $migrateState = (& docker inspect -f '{{.State.Status}} {{.State.ExitCode}}' $migrateContainer 2>$null | Select-Object -First 1)
        if ([string]::IsNullOrWhiteSpace($migrateState)) {
            $allOk = $false
            $statusParts += 'mysql-migrate=missing'
        } else {
            $migrateState = $migrateState.Trim()
            if ($migrateState -eq 'exited 0') {
                $statusParts += 'mysql-migrate=ok'
            } elseif ($migrateState -like 'exited *') {
                Write-Host "[deploy] ERROR: mysql-migrate failed (state: $migrateState)" -ForegroundColor Red
                & docker @composeArgs logs --tail=80 mysql-migrate
                exit 1
            } else {
                $allOk = $false
                $statusParts += "mysql-migrate=$migrateState"
            }
        }
    }

    foreach ($svc in $services) {
        $health = (& docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' $svc.Name 2>$null | Select-Object -First 1)
        if ([string]::IsNullOrWhiteSpace($health)) { $health = 'missing' } else { $health = $health.Trim() }
        if ($health -eq 'healthy') {
            $statusParts += "$($svc.Display)=healthy"
        } elseif ($health -eq 'unhealthy') {
            Write-Host "[deploy] ERROR: $($svc.Display) is unhealthy." -ForegroundColor Red
            & docker @composeArgs ps
            & docker @composeArgs logs --tail=80 $svc.Display
            exit 1
        } else {
            $allOk = $false
            $statusParts += "$($svc.Display)=$health"
        }
    }

    if ($allOk) {
        Write-Info "All containers are healthy."
        break
    }

    if ((Get-Date) -ge $deadline) {
        Write-Host "[deploy] ERROR: Timed out waiting for services. Current status: $($statusParts -join ', ')" -ForegroundColor Red
        & docker @composeArgs ps
        & docker @composeArgs logs --tail=80 backend
        exit 1
    }
    if (((Get-Date) - $lastReport).TotalSeconds -ge 15) {
        Write-Info ("Waiting... " + ($statusParts -join ', '))
        $lastReport = Get-Date
    }
    Start-Sleep -Seconds 3
}

# ---------- 6.5 Optional evaluation gate (after health, before success summary) ----------
if ($EvalGate) {
    $gateScript = Join-Path $Root 'scripts/eval-gate.ps1'
    if (-not (Test-Path -LiteralPath $gateScript)) {
        Fail "scripts/eval-gate.ps1 not found in $Root"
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
        Fail "cannot locate PowerShell executable to run the evaluation gate"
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
    & $hostExe @gateArgs
    $gateExit = $LASTEXITCODE
    if ($gateExit -ne 0) {
        Fail ("eval gate failed (exit {0})" -f $gateExit)
    }
    Write-Info "Evaluation gate passed."
}

# ---------- 7. Summary ----------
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
Write-Host "  Docs:            docs/deployment.md"
