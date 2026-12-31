# Запускає агента manual-qa у Claude Code. Приклади: qa/run.ps1 -Mode smoke;  qa/run.ps1 -Task "перевір нічний режим" -Target phone;  qa/run.ps1 -Mode full -Target emulator -Sizes small,tablet
param([ValidateSet('smoke', 'full', 'ask')][string]$Mode = 'smoke', [string]$Task = '', [string]$Device = '', [ValidateSet('', 'phone', 'emulator')][string]$Target = '', [string[]]$Sizes = @(), [switch]$DryRun)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.Encoding]::UTF8; $OutputEncoding = New-Object Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
if (-not (Get-Command claude -ErrorAction SilentlyContinue)) { Write-Host 'Не знайдено Claude Code (команда claude).'; exit 1 }
if (-not $Target -and $Device) { $Target = if ($Device -like 'emulator-*') { 'emulator' } else { 'phone' } }
while ($Target -notin 'phone', 'emulator') {
    $Target = switch ((Read-Host 'Де тестувати: 1 - телефон, 2 - емулятор').Trim()) { '1' { 'phone' } '2' { 'emulator' } default { '' } }
}
if ($Target -eq 'phone') {
    $adb = if ($env:ANDROID_HOME) { "$env:ANDROID_HOME\platform-tools\adb.exe" } else { 'D:\Android\Sdk\platform-tools\adb.exe' }
    $found = @(& $adb devices | Select-Object -Skip 1 | Where-Object { $_ -match "\tdevice$" -and $_ -notlike 'emulator-*' } | ForEach-Object { ($_ -split "\t")[0] })
    if ($found.Count -eq 0) { Write-Host 'Телефон не під''єднано: підключіть його через USB з увімкненим налагодженням і розблокуйте екран.'; exit 1 }
    if ($Device -and $Device -notin $found) { Write-Host "Пристрою $Device немає серед під'єднаних: $($found -join ', ')"; exit 1 }
    if ($Device) { $env:ANDROID_SERIAL = $Device } elseif ($found.Count -eq 1) { $env:ANDROID_SERIAL = $found[0] }
    $where = 'Користувач вибрав: тестувати на телефоні.'
} else {
    $known = 'small', 'phone', 'fold', 'tablet'
    if (-not $Sizes) { $in = (Read-Host 'Розміри екрана через кому: small, phone, fold, tablet [Enter - small, phone, tablet]').Trim(); $Sizes = if ($in) { $in -split '[,\s]+' } else { 'small', 'phone', 'tablet' } }
    $Sizes = @($Sizes | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim().ToLower() } | Where-Object { $_ } | Select-Object -Unique)
    $bad = @($Sizes | Where-Object { $_ -notin $known }); if ($bad.Count -or -not $Sizes.Count) { Write-Host "Невідомий розмір: $($bad -join ', '). Можна: $($known -join ', ')"; exit 1 }
    if ($Device) { $env:ANDROID_SERIAL = $Device } else { Remove-Item Env:ANDROID_SERIAL -ErrorAction SilentlyContinue }
    $where = "Користувач вибрав: тестувати на емуляторі, розміри екрана: $($Sizes -join ', ')."
}
if (-not $Task) {
    $Task = switch ($Mode) {
        'smoke' { 'Виконай сценарії з позначкою smoke і склади звіт.' }
        'full' { 'Проведи повну регресію: усі сценарії та вільне дослідження. Додай нові сценарії й склади звіт.' }
        'ask' { Read-Host 'Що перевірити' }
    }
}
$Task = "$where $Task"
Write-Host $Task
if ($DryRun) { exit 0 }
# Інтерактивний сеанс: дозволи на команди питаються у вас, перебіг видно, агента можна зупинити або уточнити завдання.
& claude --agent manual-qa ($Task -replace '"', '\"')
exit $LASTEXITCODE
