# Precise final check: are there any REAL laya references left?
# A "real" reference is a case-sensitive match of: Laya, LAYA, laya_, or the
# standalone lowercase token laya. (Substring-inside-English-words like
# PlayArrow / delayAt / onDisplayAdded are NOT real references.)
$root = "c:\Users\amardeep\Desktop\aurabeat last try"
$re = '\\\.cxx\\|\\build\\|node_modules|_deps|\\\.gradle\\|\\\.kotlin\\'
$binaryExts = '^(\.png|\.jpg|\.jpeg|\.gif|\.pdf|\.ttf|\.otf|\.car|\.zip|\.so|\.a|\.lib|\.obj|\.o|\.exe|\.dll|\.bin|\.lock|\.woff|\.woff2|\.ico)$'
# Patterns that indicate a genuine leftover, tested case-sensitively:
# The script itself now uses aurabeat naming below; these patterns catch
# any remaining old-branding references in actual source code.
$realPatterns = @('Laya', 'LAYA', 'laya_', '\blaya\b', 'layalisten', '\.laya\b', 'laya-release', 'laya_jam')
$bad = @{}
foreach ($f in (Get-ChildItem -Path $root -Recurse -File -Force -ErrorAction SilentlyContinue)) {
    if ($f.FullName -match $re) { continue }
    if ($f.Extension -match $binaryExts) { continue }
    foreach ($p in $realPatterns) {
        $m = Select-String -LiteralPath $f.FullName -Pattern $p -AllMatches -CaseSensitive:$true -ErrorAction SilentlyContinue
        if ($m) {
            $key = $f.FullName.Substring($root.Length + 1)
            if (-not $bad.ContainsKey($key)) { $bad[$key] = @() }
            foreach ($mm in $m) { $bad[$key] += ("[" + $p + "] L" + $mm.LineNumber + ": " + $mm.Line.Trim().Substring(0,[Math]::Min(150,$mm.Line.Trim().Length))) }
        }
    }
}
if ($bad.Count -eq 0) {
    Write-Host "CLEAN: no genuine laya/Laya/LAYA/laya_ references remain in any text file."
} else {
    Write-Host ("Genuine leftovers in " + $bad.Count + " files:")
    foreach ($k in ($bad.Keys | Sort-Object)) { Write-Host ("`n" + $k); $bad[$k] | ForEach-Object { Write-Host ("   " + $_) } }
}
