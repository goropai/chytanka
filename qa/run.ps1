# Запускає агента manual-qa у Claude Code. Приклади: qa/run.ps1 -Mode smoke;  qa/run.ps1 -Task "перевір нічний режим"
param([ValidateSet('smoke', 'full', 'ask')][string]$Mode = 'smoke', [string]$Task = '', [string]$Device = '')
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.Encoding]::UTF8; $OutputEncoding = New-Object Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
if (-not (Get-Command claude -ErrorAction SilentlyContinue)) { Write-Host 'Не знайдено Claude Code (команда claude).'; exit 1 }
$adb = if ($env:ANDROID_HOME) { "$env:ANDROID_HOME\platform-tools\adb.exe" } else { 'D:\Android\Sdk\platform-tools\adb.exe' }
$found = @(& $adb devices | Select-Object -Skip 1 | Where-Object { $_ -match "\tdevice$" } | ForEach-Object { ($_ -split "\t")[0] })
if ($found.Count -eq 0) { Write-Host 'Немає пристрою: підключіть телефон з USB-налагодженням або запустіть емулятор.'; exit 1 }
if ($Device) { $env:ANDROID_SERIAL = $Device } elseif ($found.Count -eq 1) { $env:ANDROID_SERIAL = $found[0] }
if (-not $Task) {
    $Task = switch ($Mode) {
        'smoke' { 'Виконай сценарії з позначкою smoke і склади звіт.' }
        'full' { 'Проведи повну регресію: усі сценарії та вільне дослідження. Додай нові сценарії й склади звіт.' }
        'ask' { Read-Host 'Що перевірити' }
    }
}
Write-Host "Пристрій: $($found -join ', '). Завдання: $Task"
# Інтерактивний сеанс: дозволи на команди питаються у вас, перебіг видно, агента можна зупинити або уточнити завдання.
& claude --agent manual-qa ($Task -replace '"', '\"')
exit $LASTEXITCODE
