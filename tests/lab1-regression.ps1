param(
    [Parameter(Mandatory = $true)][string]$CatalogJar,
    [Parameter(Mandatory = $true)][string]$OrderJar,
    [Parameter(Mandatory = $true)][string]$FrontendJar
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Net.Http

$catalogPath = (Resolve-Path -LiteralPath $CatalogJar).Path
$orderPath = (Resolve-Path -LiteralPath $OrderJar).Path
$frontendPath = (Resolve-Path -LiteralPath $FrontendJar).Path
$java = (Get-Command java -CommandType Application | Select-Object -First 1).Source
$python = (Get-Command python -CommandType Application | Select-Object -First 1).Source
$fixture = Join-Path ([IO.Path]::GetTempPath()) ('bazar-lab1-regression-' + [guid]::NewGuid())
New-Item -ItemType Directory -Path $fixture | Out-Null
$processes = [Collections.Generic.List[Diagnostics.Process]]::new()
$client = [Net.Http.HttpClient]::new()
$client.Timeout = [TimeSpan]::FromSeconds(10)

function Start-FixtureService([string]$Name, [string]$Jar, [string[]]$Properties) {
    $stdout = Join-Path $fixture "$Name.log"
    $arguments = @('-jar', ('"' + $Jar + '"'), '--server.address=127.0.0.1',
        '--server.port=0', '--spring.config.location=classpath:/application.properties')
    $arguments += $Properties | ForEach-Object { '"' + $_ + '"' }
    $process = Start-Process -FilePath $java -ArgumentList $arguments -WindowStyle Hidden -PassThru `
        -WorkingDirectory $fixture -RedirectStandardOutput $stdout `
        -RedirectStandardError (Join-Path $fixture "$Name.err.log")
    $processes.Add($process)

    $deadline = [DateTime]::UtcNow.AddSeconds(30)
    do {
        if ($process.HasExited) { throw "$Name exited. See $stdout." }
        $log = Get-Content -Raw -LiteralPath $stdout
        if ($log -match 'Tomcat started on port (\d+)') {
            return [pscustomobject]@{ Process = $process; Url = "http://127.0.0.1:$($Matches[1])" }
        }
        Start-Sleep -Milliseconds 200
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Timed out waiting for $Name. See $stdout."
}

function Stop-FixtureService([Diagnostics.Process]$Process) {
    if (-not $Process.HasExited) {
        $Process.Kill()
        if (-not $Process.WaitForExit(5000)) { throw 'A fixture process did not exit.' }
    }
}

function Assert-Case([string]$Name, [bool]$Success) {
    if (-not $Success) { throw "[FAIL] $Name" }
    Write-Host "[PASS] $Name"
}

try {
    $catalog = Start-FixtureService 'catalog' $catalogPath @(
        "--spring.datasource.url=jdbc:sqlite:$fixture/catalog.db", '--spring.sql.init.mode=always')
    $order = Start-FixtureService 'order' $orderPath @(
        "--spring.datasource.url=jdbc:sqlite:$fixture/orders.db", '--spring.sql.init.mode=always',
        "--catalog.base-url=$($catalog.Url)")
    $frontend = Start-FixtureService 'frontend' $frontendPath @(
        "--catalog.base-url=$($catalog.Url)/api/catalog", "--order.base-url=$($order.Url)/api/order")

    # Run the existing cases in a disposable copy pointed only at the fixture's Frontend.
    $legacy = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'part1-tests.ps1')
    $legacyCopy = Join-Path $fixture 'part1-tests.ps1'
    $legacy.Replace('http://localhost:8083', $frontend.Url) | Set-Content -LiteralPath $legacyCopy
    $powershellExe = (Get-Process -Id $PID).Path
    & $powershellExe -NoProfile -ExecutionPolicy Bypass -File $legacyCopy
    if ($LASTEXITCODE -ne 0) { throw 'The original five Lab 1 assertions failed.' }

    $catalogBook = "$($catalog.Url)/api/catalog/info/2"
    Invoke-RestMethod -Method Put -Uri "$($catalog.Url)/api/catalog/update/2" `
        -ContentType 'application/json' -Body '{"quantity":1}' | Out-Null
    $before = Invoke-RestMethod -Uri $catalogBook
    Assert-Case 'Last-copy fixture starts with quantity 1' ($before.quantity -eq 1)

    $buy = "$($frontend.Url)/purchase/2"
    $first = $client.PostAsync($buy, $null)
    $second = $client.PostAsync($buy, $null)
    $responses = @($first.GetAwaiter().GetResult(), $second.GetAwaiter().GetResult())
    $statuses = @($responses | ForEach-Object { [int]$_.StatusCode } | Sort-Object)
    Write-Host "Concurrent purchase statuses: $($statuses -join ', ')"
    Assert-Case 'One purchase succeeds and one receives JSON 409' (
        ($statuses -join ',') -eq '200,409' -and
        @($responses | Where-Object { $_.Content.Headers.ContentType.MediaType -eq 'application/json' }).Count -eq 2)

    $after = Invoke-RestMethod -Uri $catalogBook
    Write-Host "Catalog quantity: $($before.quantity) -> $($after.quantity)"
    Assert-Case 'Real Catalog stock reaches zero and stays nonnegative' ($after.quantity -eq 0)

    Stop-FixtureService $order.Process
    $query = @'
import pathlib
import sqlite3
import sys

db = pathlib.Path(sys.argv[1])
with sqlite3.connect(db.as_uri() + "?mode=ro", uri=True) as conn:
    print(conn.execute("SELECT COUNT(*) FROM orders WHERE book_id = 2").fetchone()[0])
'@
    $orders = $query | & $python -B - (Join-Path $fixture 'orders.db')
    if ($LASTEXITCODE -ne 0) { throw 'Could not read the isolated Orders database.' }
    Write-Host "Persisted book 2 orders: $orders"
    Assert-Case 'Only the accepted purchase was persisted' ($orders -eq '1')

    Stop-FixtureService $catalog.Process
    $unavailable = $client.GetAsync("$($frontend.Url)/info/2").GetAwaiter().GetResult()
    Assert-Case 'Frontend returns JSON 503 when its Catalog is unavailable' (
        [int]$unavailable.StatusCode -eq 503 -and
        $unavailable.Content.Headers.ContentType.MediaType -eq 'application/json')
    Write-Host 'Isolated regression totals: 10 passed, 0 failed, 0 skipped.'
} finally {
    $client.Dispose()
    foreach ($process in $processes) {
        Stop-FixtureService $process
    }
    Write-Host "Fixture logs and SQLite files: $fixture"
}
