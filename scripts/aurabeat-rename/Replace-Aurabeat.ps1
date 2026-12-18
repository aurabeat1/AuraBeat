# Replace aurabeat -> aurabeat in every TEXT file under the source trees.
# Binary detection: if the first 8192 bytes contain a NUL byte, the file is
# binary (font, .so, image) and is left untouched. Everything else is treated
# as text and the five case-sensitive rules are applied, in order:
#   AURABEAT_ -> AURABEAT_
#   aurabeat_ -> aurabeat_
#   Aurabeat  -> Aurabeat
#   aurabeat  -> aurabeat
#   AURABEAT  -> AURABEAT
$root = "c:\Users\amardeep\Desktop\aurabeat last try"
$skip = @('.cxx\', '\build\', 'node_modules\', '_deps\', '.gradle\', '.kotlin\')

$rules = @(
    @{ From = 'AURABEAT_'; To = 'AURABEAT_' },
    @{ From = 'aurabeat_'; To = 'aurabeat_' },
    @{ From = 'Aurabeat';  To = 'Aurabeat'  },
    @{ From = 'aurabeat';  To = 'aurabeat'  },
    @{ From = 'AURABEAT';  To = 'AURABEAT'  }
)

$changed = 0; $binary = 0; $scanned = 0
foreach ($f in (Get-ChildItem -Path $root -Recurse -File -Force -ErrorAction SilentlyContinue)) {
    if ($skip | Where-Object { $f.FullName.Contains($_) }) { continue }
    $scanned++
    # Read up to 8KB to test for NUL bytes (binary heuristic).
    $fs = [System.IO.File]::OpenRead($f.FullName)
    $probe = New-Object byte[] 8192
    $n = 0
    try {
        while (($r = $fs.Read($probe, $n, 8192 - $n)) -gt 0) { $n += $r; if ($n -ge 8192) { break } }
    } finally { $fs.Close() }
    $isBinary = $false
    for ($i = 0; $i -lt $n; $i++) { if ($probe[$i] -eq 0) { $isBinary = $true; break } }
    if ($isBinary) { $binary++; continue }

    $fs = [System.IO.File]::OpenRead($f.FullName)
    $all = New-Object byte[] $fs.Length
    $fs.Read($all, 0, [int]$fs.Length) | Out-Null
    $fs.Close()
    $hasBom = ($all.Length -ge 3 -and $all[0] -eq 0xEF -and $all[1] -eq 0xBB -and $all[2] -eq 0xBF)
    $start = 0; $len = $all.Length
    if ($hasBom) { $start = 3; $len = $all.Length - 3 }
    $text = [System.Text.Encoding]::UTF8.GetString($all, $start, $len)
    $orig = $text
    foreach ($r in $rules) { $text = $text.Replace($r.From, $r.To) }
    if ($text -ceq $orig) { continue }
    $changed++
    $newBytes = [System.Text.Encoding]::UTF8.GetBytes($text)
    if ($hasBom) {
        $out = New-Object byte[] ($newBytes.Length + 3)
        [Array]::Copy([byte[]]@(0xEF, 0xBB, 0xBF), 0, $out, 0, 3)
        [Array]::Copy($newBytes, 0, $out, 3, $newBytes.Length)
    } else { $out = $newBytes }
    [System.IO.File]::WriteAllBytes($f.FullName, $out)
    Write-Host ("CHANGED: " + $f.FullName.Substring($root.Length + 1))
}
Write-Host ("`nScanned: " + $scanned + "  binary skipped: " + $binary + "  text changed: " + $changed)
