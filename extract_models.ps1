$r = Invoke-RestMethod -Uri 'https://www.freeai.com/api/v1/models' -Method Get -Headers @{'Authorization'='Bearer fai_HAu4APQ08ZUD97BNo2OGn7gl-F8goXG3'}
$data = $r.data
$ids = @()
foreach ($item in $data) {
    $ids += $item.id
}
$ids | Out-File -Encoding utf8 "$env:TEMP\model_ids.txt"
Write-Output "Extracted $($ids.Count) model IDs"