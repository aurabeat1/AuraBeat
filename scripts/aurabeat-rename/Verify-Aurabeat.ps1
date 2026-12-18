# Verify: no 'aurabeat' left anywhere in source trees (all case variants).
$root = "c:\Users\amardeep\Desktop\aurabeat last try"
$re = '\\\.cxx\\|\\build\\|node_modules|_deps|\\\.gradle\\|\\\.kotlin\\'
$hitCount = 0
$files = Get-ChildItem -Path $root -Recurse -File -Force -ErrorAction SilentlyContinue |
    Where-Object { $_.FullName -notmatch $re }
Write-Host ("scanning " + $files.Count + " files")
foreach ($f in $files) {
    $hits = Select-String -LiteralPath $f.FullName -Pattern 'aurabeat' -AllMatches -CaseSensitive:$false -ErrorAction SilentlyContinue
    if ($hits) {
        $hitCount++
        Write-Host ("HIT: " + $f.FullName.Substring($root.Length + 1) + "  (" + $hits.Count + " lines)")
        $hits | Select-Object -First 5 | ForEach-Object { Write-Host ("   L" + $_.LineNumber + ": " + $_.Line.Trim().Substring(0, [Math]::Min(140, $_.Line.Trim().Length))) }
    }
}
$dirs = (Get-ChildItem -Path $root -Recurse -Directory -Force -ErrorAction SilentlyContinue |
    Where-Object { ($_.FullName -notmatch $re) -and ($_.Name.ToLower().Contains('aurabeat')) } | Measure-Object).Count
$fnames = (Get-ChildItem -Path $root -Recurse -File -Force -ErrorAction SilentlyContinue |
    Where-Object { ($_.FullName -notmatch $re) -and ($_.Name.ToLower().Contains('aurabeat')) } | Measure-Object).Count
Write-Host ""
if ($hitCount -eq 0 -and $dirs -eq 0 -and $fnames -eq 0) {
    Write-Host "CLEAN: zero 'aurabeat' references in file contents, names, or directories."
} else {
    Write-Host ("REMAINING: content hits in " + $hitCount + " files, " + $dirs + " dirs, " + $fnames + " file names")
}
