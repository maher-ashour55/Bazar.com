param(
    [string]$OutputDirectory = [IO.Path]::GetTempPath(),
    [switch]$KeepResources,
    [ValidatePattern('^bazar-lab2-check-[a-f0-9]{12}$')][string]$ImagesProject
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$composeFile = Join-Path $root 'docker-compose.yml'
$project = 'bazar-lab2-check-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
$evidence = Join-Path $OutputDirectory $project
$docker = (Get-Command docker -CommandType Application | Select-Object -First 1).Source
$python = (Get-Command python -CommandType Application | Select-Object -First 1).Source
$services = @('catalog-1', 'catalog-2', 'order-1', 'order-2', 'frontend-service')
$storage = @('catalog-1', 'catalog-2', 'order-1', 'order-2')
$purchaseKey = [guid]::NewGuid().ToString()
$previousPort = $env:BAZAR_FRONTEND_PORT
$previousBind = $env:BAZAR_FRONTEND_BIND_ADDRESS
$previousToken = $env:INTERNAL_SERVICE_TOKEN
$created = $false
$passed = 0
New-Item -ItemType Directory -Path $evidence | Out-Null
$composeFiles = @('-f', $composeFile)
if ($ImagesProject) {
    $images = @{services = @{}}
    foreach ($service in $services) {
        $images.services[$service] = @{image = "$ImagesProject-$service"}
    }
    $override = Join-Path $evidence 'image-overrides.json'
    $images | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $override -Encoding ASCII
    $composeFiles += @('-f', $override)
}

function Compose([string[]]$Command) {
    if ($MyInvocation.ExpectingInput) {
        $input | & $docker compose @composeFiles -p $project @Command
    } else {
        & $docker compose @composeFiles -p $project @Command
    }
    if ($LASTEXITCODE -ne 0) { throw "docker compose $($Command[0]) exited with $LASTEXITCODE" }
}

function Check([string]$Name, [bool]$Condition) {
    if (-not $Condition) { throw "[FAIL] $Name" }
    $script:passed++
    Write-Host "[PASS] $Name"
}

function Containers {
    $ids = @{}
    $volumes = @()
    Check 'Exactly five application containers exist in the isolated project' (
        @(Compose @('ps', '--all', '--quiet')).Count -eq $services.Count)
    foreach ($service in $services) {
        $id = Compose @('ps', '-q', $service)
        Check "$service has a running Compose container" (-not [string]::IsNullOrWhiteSpace($id))
        $raw = & $docker inspect $id
        if ($LASTEXITCODE -ne 0) { throw "Cannot inspect $service" }
        $container = (($raw -join [Environment]::NewLine) | ConvertFrom-Json)[0]
        Check "$service reports healthy" ($container.State.Health.Status -eq 'healthy')
        $ids[$service] = $container.Id

        if ($storage -contains $service) {
            $mount = @($container.Mounts | Where-Object Destination -eq '/app/data')
            Check "$service mounts its own test volume" (
                $mount.Count -eq 1 -and $mount[0].Type -eq 'volume' -and
                $mount[0].Name -eq "${project}_${service}-data")
            $volumes += $mount[0].Name
        }
    }
    Check 'Four distinct database volumes are mounted' (@($volumes | Sort-Object -Unique).Count -eq 4)
    return $ids
}

function InternalJson([string]$Service, [string]$Url) {
    return (Compose @('exec', '-T', $Service, 'curl', '-fsS', '--max-time', '10', $Url)) | ConvertFrom-Json
}

function FrontendUrl {
    $binding = Compose @('port', 'frontend-service', '8083')
    if ($binding -notmatch ':(\d+)$') { throw "Unexpected Frontend port binding $binding" }
    return "http://127.0.0.1:$($Matches[1])"
}

function BookIds([string]$BaseUrl) {
    $ids = @()
    foreach ($topic in @('distributed%20systems', 'undergraduate%20school')) {
        $items = InternalJson 'frontend-service' "$BaseUrl/api/catalog/search/$topic"
        $ids += @($items | ForEach-Object id)
    }
    return ($ids | Sort-Object) -join ','
}

function Snapshot([string]$Stage) {
    $path = Join-Path $evidence $Stage
    New-Item -ItemType Directory -Path $path | Out-Null
    foreach ($service in $storage) {
        $name = if ($service -like 'catalog-*') { 'catalog.db' } else { 'orders.db' }
        # The fixture is idle and these services use SQLite's default rollback journal.
        Compose @('cp', "${service}:/app/data/$name", (Join-Path $path "$service.db")) | Out-Host
    }
    $query = @'
import json
import pathlib
import sqlite3
import sys
from contextlib import closing

directory = pathlib.Path(sys.argv[1]).resolve()
key = sys.argv[2]

def rows(service, query, args=()):
    file = directory / (service + ".db")
    with closing(sqlite3.connect(file.as_uri() + "?mode=ro", uri=True)) as db:
        assert db.execute("PRAGMA integrity_check").fetchall() == [("ok",)]
        return db.execute(query, args).fetchall()

books = [rows(service, """
    SELECT b.id, b.title, b.topic, b.quantity, b.price, COALESCE(v.version, 0)
    FROM books b LEFT JOIN catalog_versions v ON v.book_id=b.id ORDER BY b.id
""") for service in ("catalog-1", "catalog-2")]
orders = [rows(service, "SELECT book_id, title, purchased_at FROM orders")
          for service in ("order-1", "order-2")]
ops = [rows(service, "SELECT order_id, book_id, state FROM order_operations WHERE operation_id=?", (key,))
       for service in ("order-1", "order-2")]
catalog_key = rows("catalog-1", "SELECT book_id, version, phase FROM catalog_writes WHERE operation_id=?", (key,))
peer_key = rows("catalog-2", "SELECT book_id, version FROM catalog_applies WHERE operation_id=?", (key,))
assert books[0] == books[1] and [book[0] for book in books[0]] == list(range(1, 8)), books
assert books[0][1][3:] == (2, 19.25, 2), books[0][1]
assert len(orders[0]) == 1 and orders[0] == orders[1] and orders[0][0][0] == 2, orders
assert len(ops[0]) == len(ops[1]) == 1 and ops[0][0][:2] == ops[1][0][:2], ops
assert ops[0][0][2] == "SUCCEEDED" and ops[1][0][2] == "APPLIED", ops
assert catalog_key == [(2, 2, "DONE")] and peer_key == [(2, 2)], (catalog_key, peer_key)
print(json.dumps(dict(books=books[0], orders=orders[0], operation=key, order_journals=ops,
                      catalog_journal=catalog_key, peer_journal=peer_key)))
'@
    $result = $query | & $python -B - $path $purchaseKey
    if ($LASTEXITCODE -ne 0) { throw "SQLite verification failed at $Stage" }
    $result | Set-Content -LiteralPath (Join-Path $path 'verified-rows.json') -Encoding UTF8
    return $result
}

try {
    $env:BAZAR_FRONTEND_PORT = '0'
    $env:BAZAR_FRONTEND_BIND_ADDRESS = '127.0.0.1'
    $env:INTERNAL_SERVICE_TOKEN = [guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N')
    Write-Host "Compose project $project"
    Write-Host "Evidence folder $evidence"
    Compose @('config', '--quiet')
    Check 'Compose configuration is valid' $true
    $config = ((Compose @('config', '--format', 'json')) -join [Environment]::NewLine) | ConvertFrom-Json
    foreach ($service in $config.services.PSObject.Properties.Value) {
        $service.environment.INTERNAL_SERVICE_TOKEN = '[redacted]'
    }
    $config | ConvertTo-Json -Depth 20 | Set-Content -LiteralPath (Join-Path $evidence 'compose-config.json') -Encoding UTF8
    Write-Host "Frontend cache storage $($config.services.'frontend-service'.environment.CACHE_ENABLED)"

    $created = $true
    if (-not $ImagesProject) {
        foreach ($service in $services) {
            Compose @('build', $service)
        }
    }
    Compose @('up', '-d', '--no-build', '--wait', '--wait-timeout', '150')
    Compose @('ps') | Tee-Object -FilePath (Join-Path $evidence 'initial-ps.txt') | Out-Host
    $initialIds = Containers
    $base = FrontendUrl
    Write-Host "Frontend $base"
    $health = Invoke-RestMethod -Uri "$base/internal/health/ready" -TimeoutSec 10
    Check 'Frontend is reachable through its published port' ($health.status -eq 'UP')
    $search = Invoke-RestMethod -Uri "$base/search/distributed%20systems" -TimeoutSec 10
    Check 'Public search works without internal credentials' (($search.id | Sort-Object) -join ',' -eq '1,2,5')
    foreach ($route in @('invalidate','complete')) {
        try {
            Invoke-WebRequest -UseBasicParsing -Uri "$base/internal/cache/$route/2" -Method Post `
                -ContentType 'application/json' -Body '{}' -TimeoutSec 10 | Out-Null
            $status = 200
        } catch {
            if ($null -eq $_.Exception.Response) { throw }
            $status = [int]$_.Exception.Response.StatusCode
        }
        Check "Published Frontend rejects unauthorized $route" ($status -eq 403)
    }

    foreach ($service in @('catalog-1', 'catalog-2')) {
        Check "$service returns seven seeded IDs over the Compose network" (
            (BookIds "http://${service}:8081") -eq '1,2,3,4,5,6,7')
    }
    foreach ($service in @('order-1', 'order-2')) {
        $health = InternalJson 'frontend-service' "http://${service}:8082/internal/health/ready"
        Check "$service is reachable through service discovery" ($health.service -eq $service)
    }

    $book = Invoke-RestMethod -Uri "$base/info/2" -TimeoutSec 10
    $null = Invoke-RestMethod -Uri "$base/info/2" -TimeoutSec 10
    Check 'Frontend returns the initial stock before the administrative update' ($book.quantity -eq 5)
    $changed = '{"price":19.25,"quantity":3}' | Compose @('exec', '-T', 'frontend-service', 'curl',
        '-fsS', '--max-time', '20', '-X', 'PUT', '-H', 'Content-Type: application/json',
        '--data-binary', '@-', 'http://catalog-2:8081/api/catalog/update/2') | ConvertFrom-Json
    Check 'An administrative update through Catalog secondary is acknowledged' (
        $changed.quantity -eq 3 -and $changed.price -eq 19.25)
    $book = Invoke-RestMethod -Uri "$base/info/2" -TimeoutSec 10
    Check 'Frontend sees the administrative update after its earlier lookups' (
        $book.quantity -eq 3 -and $book.price -eq 19.25)

    $headers = @{ 'Idempotency-Key' = $purchaseKey }
    $purchase = Invoke-RestMethod -Uri "$base/purchase/2" -Method Post -Headers $headers -TimeoutSec 35
    $replay = Invoke-RestMethod -Uri "$base/purchase/2" -Method Post -Headers $headers -TimeoutSec 35
    Check 'Purchase and same-key replay return the same purchase result' (
        $purchase.message -like 'bought book*' -and $replay.message -eq $purchase.message)
    $book = Invoke-RestMethod -Uri "$base/info/2" -TimeoutSec 10
    Check 'Frontend sees one decrement after purchase and replay' ($book.quantity -eq 2 -and $book.price -eq 19.25)
    $initial = Snapshot 'initial'
    Check 'All four SQLite snapshots contain the expected replicated rows' (-not [string]::IsNullOrEmpty($initial))
    Write-Host "Purchase operation $purchaseKey"
    Compose @('logs', '--no-color', '--timestamps') |
        Set-Content -LiteralPath (Join-Path $evidence 'initial-logs.txt') -Encoding UTF8

    Compose @('restart')
    Compose @('up', '-d', '--no-build', '--wait', '--wait-timeout', '150')
    $restartedIds = Containers
    Check 'A restart retained every original container' (
        @($services | Where-Object { $restartedIds[$_] -ne $initialIds[$_] }).Count -eq 0)
    Check 'SQLite records survive restarting the five containers' ((Snapshot 'restarted') -ceq $initial)

    Compose @('up', '-d', '--no-build', '--force-recreate', '--wait', '--wait-timeout', '150')
    Compose @('ps') | Tee-Object -FilePath (Join-Path $evidence 'recreated-ps.txt') | Out-Host
    $recreatedIds = Containers
    Check 'Compose replaced every container' (
        @($services | Where-Object { $recreatedIds[$_] -eq $restartedIds[$_] }).Count -eq 0)
    Check 'SQLite records survive container recreation with the original volumes' (
        (Snapshot 'recreated') -ceq $initial)
    $base = FrontendUrl
    $book = Invoke-RestMethod -Uri "$base/info/2" -TimeoutSec 10
    Check 'Frontend serves the persisted book after recreation' ($book.quantity -eq 2 -and $book.price -eq 19.25)
    $mode = $config.services.'frontend-service'.environment.CACHE_ENABLED
    Push-Location $root
    try {
        & $python -B (Join-Path $PSScriptRoot 'lab2-integration.py') $project $base $mode `
            (Join-Path $evidence 'extended.json')
        if ($LASTEXITCODE -ne 0) { throw 'Extended five-service integration checks failed' }
    } finally {
        Pop-Location
    }
    Check 'Public routing, cache metrics, security and independent journals passed' $true
    Write-Host "Deployment totals: $passed passed, 0 failed, 0 skipped."
} finally {
    try {
        if ($created) {
            try {
                Compose @('logs', '--no-color', '--timestamps') |
                    Set-Content -LiteralPath (Join-Path $evidence 'compose.log') -Encoding UTF8
            } finally {
                if (-not $KeepResources) {
                    Compose @('down', '--volumes', '--remove-orphans')
                }
            }
        }
    } finally {
        $env:BAZAR_FRONTEND_PORT = $previousPort
        $env:BAZAR_FRONTEND_BIND_ADDRESS = $previousBind
        $env:INTERNAL_SERVICE_TOKEN = $previousToken
        Write-Host "Deployment evidence $evidence"
    }
}
