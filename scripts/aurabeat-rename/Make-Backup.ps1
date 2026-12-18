Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$srcRoot = "c:\Users\amardeep\Desktop\aurabeat last try"
$zipPath = "c:\Users\amardeep\Desktop\aurabeat-backup-pre-rename.zip"
# Literal substrings that mark generated / cache directories to exclude.
$skip = @('.cxx\', '\build\', 'node_modules\', '_deps\', '.gradle\', '.kotlin\')

function Test-Skip([string]$p) {
    foreach ($t in $skip) { if ($p.Contains($t)) { return $true } }
    return $false
}

if (Test-Path $zipPath) { Remove-Item $zipPath -Force }

$files = Get-ChildItem -Path $srcRoot -Recurse -File -Force -ErrorAction SilentlyContinue |
    Where-Object { -not (Test-Skip $_.FullName) }
Write-Host ("files to include: " + $files.Count)

$zip = [System.IO.Compression.ZipFile]::Open($zipPath, [System.IO.FileMode]::Create)
$count = 0
$missed = 0
foreach ($f in $files) {
    $rel = $f.FullName.Substring($srcRoot.Length + 1).Replace('\', '/')
    try {
        $entry = $zip.CreateEntry($rel, [System.IO.Compression.CompressionLevel]::Optimal)
        $in = [System.IO.File]::OpenRead($f.FullName)
        $st = $entry.Open()
        $in.CopyTo($st)
        $st.Close(); $in.Close()
        $count++
    } catch {
        $missed++
    }
}
$zip.Dispose()
Write-Host ("wrote entries: " + $count + "  (skipped/missed: " + $missed + ")")
Write-Host ("zip size: " + [math]::Round((Get-Item $zipPath).Length / 1MB, 1) + " MB")
