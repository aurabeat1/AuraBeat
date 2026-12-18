# Rename aurabeat -> aurabeat in directory and file names (all case variants).
# Directories are processed deepest-first so parent renames don't break child paths.

$root = "c:\Users\amardeep\Desktop\aurabeat last try"

function Test-Skip([string]$path) {
    foreach ($t in @('.cxx\', '\build\', 'node_modules\', '_deps\', '.gradle\', '.kotlin\')) {
        if ($path.Contains($t)) { return $true }
    }
    return $false
}

function New-Segment([string]$s) {
    if ($s.Contains('AURABEAT_')) { $s = $s.Replace('AURABEAT_', 'AURABEAT_') }
    if ($s.Contains('aurabeat_')) { $s = $s.Replace('aurabeat_', 'aurabeat_') }
    if ($s.Contains('Aurabeat')) { $s = $s.Replace('Aurabeat', 'Aurabeat') }
    if ($s.Contains('aurabeat')) { $s = $s.Replace('aurabeat', 'aurabeat') }
    return $s
}

# 1. Directories, deepest first (longest full path = deepest).
$allDirs = Get-ChildItem -Path $root -Recurse -Directory -Force -ErrorAction SilentlyContinue |
    Where-Object {
        (-not (Test-Skip $_.FullName)) -and
        ($_.Name.ToLower().Contains('aurabeat'))
    } |
    Sort-Object { $_.FullName.Length } -Descending

$dirCount = 0
$skipped = @()
foreach ($d in $allDirs) {
    $newName = New-Segment $d.Name
    $target = [System.IO.Path]::Combine($d.Parent.FullName, $newName)
    if (-not (Test-Path -LiteralPath $target)) {
        [System.IO.Directory]::Move($d.FullName, $target)
        $dirCount++
        Write-Host ("DIR : " + $d.FullName.Substring($root.Length + 1) + ' -> ' + $newName)
    } else {
        $skipped += $d.FullName + ' (target exists, skipped)'
    }
}
Write-Host ("Directories renamed: " + $dirCount)

# 2. Files.
$files = Get-ChildItem -Path $root -Recurse -File -Force -ErrorAction SilentlyContinue |
    Where-Object {
        (-not (Test-Skip $_.FullName)) -and
        ($_.Name.ToLower().Contains('aurabeat'))
    } |
    Sort-Object { $_.FullName.Length } -Descending

$fileCount = 0
foreach ($f in $files) {
    $newName = New-Segment $f.Name
    $target = [System.IO.Path]::Combine($f.Directory.FullName, $newName)
    if (-not (Test-Path -LiteralPath $target)) {
        [System.IO.File]::Move($f.FullName, $target)
        $fileCount++
        Write-Host ("FILE: " + $f.FullName.Substring($root.Length + 1) + ' -> ' + $newName)
    } else {
        $skipped += $f.FullName + ' (target exists, skipped)'
    }
}
Write-Host ("Files renamed: " + $fileCount)

if ($skipped.Count -gt 0) {
    Write-Host 'SKIPPED:'
    $skipped | ForEach-Object { Write-Host "  " + $_ }
}
