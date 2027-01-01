$checks = [ordered]@{
  'WindowsTerminal' = (Test-Path "$env:LOCALAPPDATA\Microsoft\WindowsApps\wt.exe")
  'ConEmu' = (Test-Path 'C:\Program Files\ConEmu\ConEmu.exe') -or (Test-Path "$env:USERPROFILE\Scoop\apps\conemu")
  'VSCode' = (Test-Path "$env:LOCALAPPDATA\Programs\Microsoft VS Code\Code.exe") -or (Test-Path 'C:\Program Files\Microsoft VS Code\Code.exe')
  'PowerShell' = (Test-Path 'C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe')
}
foreach ($k in $checks.Keys) { "$k=$($checks[$k])" }
