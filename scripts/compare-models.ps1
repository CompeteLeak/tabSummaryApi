<#
.SYNOPSIS
  Compare summary quality between Claude models using the real API code path.

.DESCRIPTION
  Run the API locally once per model, then run this script once per model with a label.
  It fetches each page in urls.txt, extracts its visible text roughly the way the extension
  does, sends it to the local /api/summarize, and saves the result under compare-results\<label>\.
  With -Report it writes compare-results\report.md showing every model's summary side by side.

  Each summary is a real Claude call billed to the API key the local API uses (Haiku ~0.04 cents,
  Opus 4.6 ~2 cents per page).

.EXAMPLE
  # Window 1:  $env:CLAUDE_MODEL = "claude-haiku-5-5";  mvn spring-boot:run "-Dspring-boot.run.profiles=local"
  # Window 2:  .\scripts\compare-models.ps1 -Label haiku-5-5
  # Stop the API, restart it with $env:CLAUDE_MODEL = "claude-opus-4-6", then:
  #            .\scripts\compare-models.ps1 -Label opus-4-6
  #            .\scripts\compare-models.ps1 -Report
#>
param(
    [string]$Label,
    [string]$UrlFile = (Join-Path $PSScriptRoot 'urls.txt'),
    [string]$ApiUrl = 'http://localhost:8080/api/summarize',
    [switch]$Report
)

$ErrorActionPreference = 'Stop'
$outRoot = Join-Path (Split-Path $PSScriptRoot -Parent) 'compare-results'

function Get-PageText([string]$Url) {
    $html = (Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 30).Content
    $html = [regex]::Replace($html, '(?is)<(script|style|noscript|svg|nav|footer|header)[^>]*>.*?</\1>', ' ')
    $text = [regex]::Replace($html, '(?s)<[^>]+>', ' ')
    $text = [System.Net.WebUtility]::HtmlDecode($text)
    $text = [regex]::Replace($text, '\s+', ' ').Trim()
    if ($text.Length -gt 8000) { $text = $text.Substring(0, 8000) }   # same cap as the extension
    return $text
}

if ($Report) {
    if (-not (Test-Path $outRoot)) { throw "No results yet in $outRoot - run with -Label first." }
    $labels = Get-ChildItem $outRoot -Directory | Select-Object -ExpandProperty Name
    $urls = Get-Content $UrlFile | Where-Object { $_.Trim() -and -not $_.Trim().StartsWith('#') }
    $md = New-Object System.Text.StringBuilder
    [void]$md.AppendLine('# Model comparison')
    [void]$md.AppendLine('')
    [void]$md.AppendLine('Models: ' + ($labels -join ', '))
    $i = 0
    foreach ($u in $urls) {
        $i++
        [void]$md.AppendLine('')
        [void]$md.AppendLine("## $i. $u")
        foreach ($l in $labels) {
            $f = Join-Path $outRoot "$l\$('{0:D2}' -f $i).json"
            [void]$md.AppendLine('')
            [void]$md.AppendLine("### $l")
            if (-not (Test-Path $f)) { [void]$md.AppendLine('_missing_'); continue }
            $r = Get-Content $f -Raw | ConvertFrom-Json
            if ($r.error) { [void]$md.AppendLine("**Error:** $($r.error)"); continue }
            [void]$md.AppendLine("**$($r.title)** ($($r.seconds)s)")
            [void]$md.AppendLine('')
            [void]$md.AppendLine($r.summary)
            foreach ($k in $r.keyPoints) { [void]$md.AppendLine("- $k") }
        }
    }
    $reportPath = Join-Path $outRoot 'report.md'
    Set-Content -Path $reportPath -Value $md.ToString() -Encoding UTF8
    Write-Host "Report written to $reportPath"
    return
}

if (-not $Label) { throw 'Pass -Label <name>, e.g. -Label haiku-5-5 (or -Report to build the side-by-side report).' }
$urls = Get-Content $UrlFile | Where-Object { $_.Trim() -and -not $_.Trim().StartsWith('#') }
$outDir = Join-Path $outRoot $Label
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

$i = 0
foreach ($u in $urls) {
    $i++
    $file = Join-Path $outDir ('{0:D2}.json' -f $i)
    Write-Host ("[{0}/{1}] {2}" -f $i, $urls.Count, $u)
    try {
        $text = Get-PageText $u
        $body = @{ url = $u; content = $text } | ConvertTo-Json -Compress
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        $res = Invoke-RestMethod -Method Post -Uri $ApiUrl -ContentType 'application/json; charset=utf-8' `
                                 -Body ([System.Text.Encoding]::UTF8.GetBytes($body)) -TimeoutSec 120
        $sw.Stop()
        $res | Add-Member -NotePropertyName seconds -NotePropertyValue ([math]::Round($sw.Elapsed.TotalSeconds, 1))
        $res | ConvertTo-Json -Depth 5 | Set-Content -Path $file -Encoding UTF8
        Write-Host ("    {0}  ({1}s)" -f $res.title, $res.seconds)
    } catch {
        @{ error = $_.Exception.Message } | ConvertTo-Json | Set-Content -Path $file -Encoding UTF8
        Write-Host "    ERROR: $($_.Exception.Message)" -ForegroundColor Red
    }
}
Write-Host "Saved to $outDir"
