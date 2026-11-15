
$ErrorActionPreference = "Stop"

$baseUrl = "http://localhost:8083"
$passed = 0
$failed = 0

function Test-Result {
    param(
        [string]$Name,
        [bool]$Success
    )

    if ($Success) {
        Write-Host "[PASS] $Name" -ForegroundColor Green
        $script:passed++
    } else {
        Write-Host "[FAIL] $Name" -ForegroundColor Red
        $script:failed++
    }
}

function Get-HttpStatus {
    param(
        [string]$Url,
        [string]$Method = "Get"
    )

    try {
        $response = Invoke-WebRequest -Uri $Url -Method $Method
        return [int]$response.StatusCode
    } catch {
        if ($null -ne $_.Exception.Response) {
            return [int]$_.Exception.Response.StatusCode
        }
        throw
    }
}

Write-Host "=== Bazar.com Part 1 Integration Tests ==="

# Test 1: Search
$books = Invoke-RestMethod `
    -Uri "$baseUrl/search/distributed%20systems" `
    -Method Get

Test-Result "Search returns books" ($null -ne $books -and @($books).Count -ge 2)

# Test 2: Book information
$book = Invoke-RestMethod `
    -Uri "$baseUrl/info/1" `
    -Method Get

Test-Result "Book information is valid" (
    $null -ne $book.title -and
    $book.price -eq 40 -and
    $book.quantity -ge 0
)

# Test 3: Missing book
$status = Get-HttpStatus "$baseUrl/purchase/999" "Post"
Test-Result "Missing book returns 404" ($status -eq 404)

# Test 4: Successful purchase and stock update
$before = Invoke-RestMethod -Uri "$baseUrl/info/1" -Method Get

if ($before.quantity -gt 0) {
    $purchase = Invoke-RestMethod `
        -Uri "$baseUrl/purchase/1" `
        -Method Post

    $after = Invoke-RestMethod -Uri "$baseUrl/info/1" -Method Get

    Test-Result "Purchase succeeds" (
        $purchase.message -like "bought book*"
    )

    Test-Result "Stock decreases by one" (
        $after.quantity -eq ($before.quantity - 1)
    )
} else {
    Test-Result "Purchase succeeds" $false
    Test-Result "Stock decreases by one" $false
}

Write-Host ""
Write-Host "=== Test Summary ==="
Write-Host "Passed: $passed"
Write-Host "Failed: $failed"

if ($failed -gt 0) {
    exit 1
}

exit 0
