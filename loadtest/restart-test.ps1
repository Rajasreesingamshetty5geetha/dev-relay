<#
.SYNOPSIS
  Crash-recovery check for the DevRelay engine.

.DESCRIPTION
  1. Resets the mocks, stores PAYMENT_KEY and creates a fresh order workflow.
  2. Puts the inventory mock on TIMEOUT and sends signed webhooks (200 by default).
  3. Restarts the engine container part-way through the run; sends keep retrying until it is back.
  4. Heals inventory and waits for every execution to reach a terminal status.
  5. Fails when any execution is still in flight, when the execution count does not match the
     orders sent, or when the mock ledger shows an order charged more than once.

.EXAMPLE
  docker compose -f deploy/compose.full.yml up -d --build
  powershell -ExecutionPolicy Bypass -File loadtest/restart-test.ps1

.EXAMPLE
  # Engine started some other way, in a container named devrelay-engine:
  powershell -File loadtest/restart-test.ps1 -EngineContainer devrelay-engine -EngineMockUrl http://localhost:8099
#>
[CmdletBinding()]
param(
    [string]$EngineUrl = 'http://localhost:8098',
    [string]$MockUrl = 'http://localhost:8099',
    [string]$ApiKey = 'dev-key-123',
    # Base URL the engine itself uses to reach the mocks (service name inside compose/k8s).
    [string]$EngineMockUrl = 'http://mock-apis:8099',
    [string]$ComposeFile = (Join-Path $PSScriptRoot '..\deploy\compose.full.yml'),
    [string]$EngineService = 'engine',
    # When set, the script runs `docker restart <EngineContainer>` instead of using compose.
    [string]$EngineContainer = '',
    [int]$Count = 200,
    [int]$RestartAfter = 100,
    [int]$TimeoutHoldSec = 15,
    [int]$SettleTimeoutSec = 300
)

$ErrorActionPreference = 'Stop'
$EngineUrl = $EngineUrl.TrimEnd('/')
$MockUrl = $MockUrl.TrimEnd('/')
$EngineMockUrl = $EngineMockUrl.TrimEnd('/')
$Utf8 = New-Object System.Text.UTF8Encoding($false)
$Terminal = @('SUCCEEDED', 'FAILED', 'CANCELLED')

function Write-Step([string]$Text) {
    Write-Host ''
    Write-Host "== $Text" -ForegroundColor Cyan
}

function Invoke-Json {
    param(
        [string]$Method,
        [string]$Url,
        $Body = $null,
        [string]$RawBody = $null,
        [hashtable]$Headers = @{},
        [switch]$WithApiKey,
        [int]$TimeoutSec = 15
    )
    $h = @{} + $Headers
    if ($WithApiKey) { $h['X-Api-Key'] = $ApiKey }
    $req = @{ Method = $Method; Uri = $Url; Headers = $h; UseBasicParsing = $true; TimeoutSec = $TimeoutSec }
    if ($null -ne $Body) { $RawBody = ($Body | ConvertTo-Json -Depth 30 -Compress) }
    if ($RawBody) {
        $req['Body'] = $Utf8.GetBytes($RawBody)
        $req['ContentType'] = 'application/json'
    }
    $status = 0
    $text = ''
    try {
        $res = Invoke-WebRequest @req
        $status = [int]$res.StatusCode
        $text = [string]$res.Content
    }
    catch {
        $resp = $null
        if ($_.Exception.PSObject.Properties['Response']) { $resp = $_.Exception.Response }
        if ($null -ne $resp) {
            $status = [int]$resp.StatusCode
            if ($_.ErrorDetails -and $_.ErrorDetails.Message) {
                $text = $_.ErrorDetails.Message
            }
            elseif ($resp.PSObject.Methods['GetResponseStream']) {
                try {
                    $reader = New-Object System.IO.StreamReader($resp.GetResponseStream())
                    $text = $reader.ReadToEnd()
                }
                catch { $text = '' }
            }
        }
        else {
            $text = $_.Exception.Message
        }
    }
    $data = $null
    if ($text) { try { $data = $text | ConvertFrom-Json } catch { $data = $null } }
    [pscustomobject]@{ Status = $status; Data = $data; Text = $text }
}

function Get-Signature([string]$Secret, [string]$Body) {
    $hmac = New-Object System.Security.Cryptography.HMACSHA256 (, $Utf8.GetBytes($Secret))
    try {
        $hash = $hmac.ComputeHash($Utf8.GetBytes($Body))
        return -join ($hash | ForEach-Object { $_.ToString('x2') })
    }
    finally { $hmac.Dispose() }
}

function Wait-Engine([int]$TimeoutSec = 120) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $r = Invoke-Json -Method GET -Url "$EngineUrl/actuator/health" -TimeoutSec 3
        if ($r.Status -eq 200 -and $r.Data -and $r.Data.status -eq 'UP') { return }
        Start-Sleep -Milliseconds 1000
    }
    throw "Engine at $EngineUrl did not report UP within $TimeoutSec s"
}

function Set-Behaviour([string]$Service, [string[]]$Modes) {
    foreach ($m in $Modes) {
        $r = Invoke-Json -Method POST -Url "$MockUrl/admin/behaviour" -Body ([ordered]@{ service = $Service; mode = $m })
        if ($r.Status -ge 200 -and $r.Status -lt 300) {
            Write-Host "   $Service -> $m"
            return
        }
    }
    throw "Mock rejected every mode in [$($Modes -join ', ')] for $Service"
}

function Send-Hook([string]$WorkflowId, [string]$Secret, [string]$Body, [int]$RetrySec = 120) {
    $sig = Get-Signature $Secret $Body
    $deadline = (Get-Date).AddSeconds($RetrySec)
    while ($true) {
        $r = Invoke-Json -Method POST -Url "$EngineUrl/hooks/$WorkflowId" -RawBody $Body `
            -Headers @{ 'X-DevRelay-Signature' = "sha256=$sig" } -TimeoutSec 10
        if ($r.Status -eq 200 -or $r.Status -eq 202) { return $r }
        $transient = ($r.Status -eq 0 -or $r.Status -ge 500)
        if (-not $transient -or (Get-Date) -gt $deadline) { return $r }
        Start-Sleep -Milliseconds 500
    }
}

function Get-AllExecutions([string]$WorkflowId) {
    $all = @{}
    $before = $null
    for ($page = 0; $page -lt 50; $page++) {
        $url = "$EngineUrl/api/executions?workflowId=$WorkflowId&limit=200"
        if ($before) { $url += '&before=' + [uri]::EscapeDataString($before) }
        $r = Invoke-Json -Method GET -Url $url -WithApiKey
        if ($r.Status -ne 200) { throw "GET /api/executions failed: $($r.Status) $($r.Text)" }
        $items = @()
        if ($r.Data -is [System.Array]) { $items = $r.Data }
        elseif ($r.Data -and $r.Data.PSObject.Properties['items']) { $items = @($r.Data.items) }
        elseif ($r.Data -and $r.Data.PSObject.Properties['content']) { $items = @($r.Data.content) }
        $added = 0
        foreach ($e in $items) {
            if (-not $all.ContainsKey($e.id)) { $all[$e.id] = $e; $added++ }
            else { $all[$e.id] = $e }
        }
        if ($items.Count -lt 200 -or $added -eq 0) { break }
        $before = [string]$items[$items.Count - 1].startedAt
    }
    return @($all.Values)
}

$stamp = (Get-Date).ToUniversalTime().ToString('yyyyMMddHHmmss')
$prefix = "rt-$stamp-"
$failures = New-Object System.Collections.Generic.List[string]

Write-Step 'Waiting for engine and resetting mocks'
Wait-Engine
$reset = Invoke-Json -Method POST -Url "$MockUrl/admin/reset"
if ($reset.Status -ge 300 -or $reset.Status -eq 0) { throw "Mock reset failed: $($reset.Status) $($reset.Text)" }
Set-Behaviour 'inventory' @('OK', 'NORMAL')

Write-Step 'Storing PAYMENT_KEY and creating the workflow'
$sec = Invoke-Json -Method POST -Url "$EngineUrl/api/secrets" -WithApiKey -Body ([ordered]@{ name = 'PAYMENT_KEY'; value = "restart-test-$stamp" })
if ($sec.Status -ge 300 -or $sec.Status -eq 0) { throw "Storing secret failed: $($sec.Status) $($sec.Text)" }

$definition = [ordered]@{
    name    = "restart-test-$stamp"
    trigger = [ordered]@{ type = 'webhook'; idempotencyKey = '$.orderId' }
    steps   = @(
        [ordered]@{
            id          = 'payment'
            method      = 'POST'
            url         = "$EngineMockUrl/payments/charge"
            headers     = [ordered]@{ Authorization = 'Bearer {{secrets.PAYMENT_KEY}}' }
            body        = [ordered]@{ orderId = '{{trigger.orderId}}'; amount = '{{trigger.amount}}' }
            timeoutMs   = 3000
            expect      = @(200, 201)
            retry       = [ordered]@{ maxAttempts = 4; backoff = 'EXPONENTIAL'; initialMs = 1000; maxMs = 8000; jitter = $true }
            safeToRetry = $true
            critical    = $true
            compensate  = [ordered]@{
                method = 'POST'
                url    = "$EngineMockUrl/payments/refund"
                body   = [ordered]@{ paymentId = '{{steps.payment.body.paymentId}}' }
            }
        },
        [ordered]@{
            id          = 'inventory'
            method      = 'POST'
            url         = "$EngineMockUrl/inventory/reserve"
            body        = [ordered]@{ orderId = '{{trigger.orderId}}' }
            timeoutMs   = 2000
            expect      = @(200, 201)
            retry       = [ordered]@{ maxAttempts = 12; backoff = 'EXPONENTIAL'; initialMs = 1000; maxMs = 8000; jitter = $true }
            safeToRetry = $true
            critical    = $true
            compensate  = [ordered]@{
                method = 'POST'
                url    = "$EngineMockUrl/inventory/release"
                body   = [ordered]@{ reservationId = '{{steps.inventory.body.reservationId}}' }
            }
        },
        [ordered]@{
            id     = 'shipping'
            method = 'POST'
            url    = "$EngineMockUrl/shipping/create"
            body   = [ordered]@{ orderId = '{{trigger.orderId}}' }
            expect = @(200, 201)
        }
    )
}
$wf = Invoke-Json -Method POST -Url "$EngineUrl/api/workflows" -WithApiKey -Body ([ordered]@{ definition = $definition })
if ($wf.Status -ne 201 -and $wf.Status -ne 200) { throw "Creating workflow failed: $($wf.Status) $($wf.Text)" }
$workflowId = [string]$wf.Data.id
$secret = [string]$wf.Data.webhookSecret
Write-Host "   workflow $workflowId"

Write-Step 'Inventory -> TIMEOUT'
Set-Behaviour 'inventory' @('TIMEOUT')

Write-Step "Sending $Count signed webhooks (engine restart after $RestartAfter)"
$restartJob = $null
$accepted = 0
$duplicates = 0
$rejected = New-Object System.Collections.Generic.List[string]
for ($i = 1; $i -le $Count; $i++) {
    if ($i -eq $RestartAfter + 1) {
        Write-Host "   restarting engine..." -ForegroundColor Yellow
        $restartJob = Start-Job -ScriptBlock {
            param($container, $file, $service)
            if ($container) { docker restart $container } else { docker compose -f $file restart $service }
            if ($LASTEXITCODE -ne 0) { throw 'restart failed' }
        } -ArgumentList $EngineContainer, $ComposeFile, $EngineService
    }
    $order = [ordered]@{
        orderId = '{0}{1:D4}' -f $prefix, $i
        amount  = [math]::Round(10 + (Get-Random -Minimum 0 -Maximum 19000) / 100.0, 2)
        email   = "restart$i@example.com"
    }
    $body = $order | ConvertTo-Json -Compress
    $r = Send-Hook $workflowId $secret $body
    if ($r.Status -eq 202) { $accepted++ }
    elseif ($r.Status -eq 200) { $duplicates++ }
    else { $rejected.Add("$($order.orderId): $($r.Status) $($r.Text)") }
    if ($i % 25 -eq 0) { Write-Host "   sent $i" }
}
if ($restartJob) {
    Wait-Job $restartJob | Out-Null
    $jobState = $restartJob.State
    Receive-Job $restartJob -ErrorAction SilentlyContinue | Out-Null
    Remove-Job $restartJob
    if ($jobState -ne 'Completed') { $failures.Add("engine restart job ended as $jobState") }
}
Wait-Engine
Write-Host "   accepted=$accepted duplicate=$duplicates rejected=$($rejected.Count)"
# A webhook retried across the restart may legitimately come back as a duplicate.
if ($rejected.Count -gt 0) { $failures.Add("$($rejected.Count) webhooks rejected, first: $($rejected[0])") }

Write-Step "Holding inventory on TIMEOUT for $TimeoutHoldSec s, then healing"
Start-Sleep -Seconds $TimeoutHoldSec
Set-Behaviour 'inventory' @('OK', 'NORMAL')

Write-Step "Waiting up to $SettleTimeoutSec s for all executions to finish"
$deadline = (Get-Date).AddSeconds($SettleTimeoutSec)
$executions = @()
while ($true) {
    $executions = Get-AllExecutions $workflowId
    $open = @($executions | Where-Object { $Terminal -notcontains $_.status })
    Write-Host ("   {0} executions, {1} still in flight" -f $executions.Count, $open.Count)
    if ($open.Count -eq 0 -and $executions.Count -ge $Count) { break }
    if ((Get-Date) -gt $deadline) { break }
    Start-Sleep -Seconds 3
}

$byStatus = $executions | Group-Object status | Sort-Object Name
Write-Host ''
$byStatus | ForEach-Object { Write-Host ("   {0,-16} {1}" -f $_.Name, $_.Count) }
$stuck = @($executions | Where-Object { $Terminal -notcontains $_.status })
if ($stuck.Count -gt 0) {
    $sample = ($stuck | Select-Object -First 5 | ForEach-Object { "$($_.id) [$($_.status) @ $($_.currentStep)]" }) -join ', '
    $failures.Add("$($stuck.Count) executions stuck, e.g. $sample")
}
if ($executions.Count -ne $Count) { $failures.Add("expected $Count executions, found $($executions.Count)") }

Write-Step 'Checking the mock ledger'
$ledger = Invoke-Json -Method GET -Url "$MockUrl/admin/ledger"
if ($ledger.Status -ne 200) { throw "GET /admin/ledger failed: $($ledger.Status) $($ledger.Text)" }
$charges = @($ledger.Data.charges | Where-Object { $_.orderId -and ([string]$_.orderId).StartsWith($prefix) })
$doubles = @($charges | Group-Object orderId | Where-Object { $_.Count -gt 1 })
$paymentIds = @{}
foreach ($c in $charges) { $paymentIds[[string]$c.paymentId] = $true }
$refunds = @($ledger.Data.refunds | Where-Object { $paymentIds.ContainsKey([string]$_.paymentId) })
$failed = @($executions | Where-Object { $_.status -eq 'FAILED' }).Count
Write-Host ("   charges={0} refunds={1} doubleCharges={2} duplicatesPrevented={3}" -f $charges.Count, $refunds.Count, $doubles.Count, $ledger.Data.duplicatesPrevented)
if ($doubles.Count -gt 0) {
    $failures.Add("$($doubles.Count) orders charged more than once, e.g. $(($doubles | Select-Object -First 5 | ForEach-Object Name) -join ', ')")
}
if ($refunds.Count -lt $failed) { $failures.Add("$failed executions FAILED but only $($refunds.Count) refunds recorded") }

Write-Host ''
if ($failures.Count -eq 0) {
    Write-Host 'PASS: no stuck executions, no double charges' -ForegroundColor Green
    exit 0
}
Write-Host 'FAIL' -ForegroundColor Red
$failures | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red }
exit 1
