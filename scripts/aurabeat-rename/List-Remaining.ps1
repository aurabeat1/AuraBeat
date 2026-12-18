# List every text file (excluding known binary extensions) that still contains 'aurabeat', grouped by extension.
$root = "c:\Users\amardeep\Desktop\aurabeat last try"
$re = '\\\.cxx\\|\\build\\|node_modules|_deps|\\\.gradle\\|\\\.kotlin\\'
$binaryExts = '^(\.png|\.jpg|\.jpeg|\.gif|\.pdf|\.ttf|\.otf|\.car|\.zip|\.so|\.a|\.lib|\.obj|\.o|\.exe|\.dll|\.bin|\.lock|\.woff|\.woff2|\.ico|\.svgz)$'
$byExt = @{}
$byFile = @{}
foreach ($f in (Get-ChildItem -Path $root -Recurse -File -Force -ErrorAction SilentlyContinue)) {
    if ($f.FullName -match $re) { continue }
    if ($f.Extension -match $binaryExts) { continue }
    $hits = Select-String -LiteralPath $f.FullName -Pattern 'aurabeat' -AllMatches -CaseSensitive:$false -ErrorAction SilentlyContinue
    if ($hits) {
        $ext = $f.Extension
        if (-not $byExt.ContainsKey($ext)) { $byExt[$ext] = 0; $byFile[$ext] = @() }
        $byExt[$ext]++
        $byFile[$ext] += ($f.FullName.Substring($root.Length + 1) + "  (" + $hits.Count + " lines)")
    }
}
foreach ($ext in ($byExt.Keys | Sort-Object)) {
    Write-Host ("`n=== " + $ext + "  (" + $byExt[$ext] + " files) ===")
    $byFile[$ext] | ForEach-Object { Write-Host ("  " + $_) }
}
if ($byExt.Count -eq 0) { Write-Host "`nCLEAN: no text files contain 'aurabeat'." }
else { Write-Host ("`nTotal remaining text files with aurabeat: " + ($byExt.Values | Measure-Object -Sum).Sum + " across " + $byExt.Count + " extensions") }
