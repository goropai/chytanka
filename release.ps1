# Публікація версії: .\release.ps1 0.2.0 "Що нового"
# Збільшує versionCode, запускає тести, збирає підписаний APK і створює GitHub Release, звідки застосунок оновлюється.
param([Parameter(Mandatory)][ValidatePattern('^\d+\.\d+\.\d+$')][string]$Version, [string]$Notes = "")
$ErrorActionPreference = 'Stop'
if (-not (Test-Path keystore.properties)) { throw 'Немає keystore.properties: непідписаний APK не встановиться як оновлення.' }
$file = Join-Path $PSScriptRoot 'app\build.gradle.kts'
$text = [IO.File]::ReadAllText($file)
if ($text -notmatch "versionName = `"$([regex]::Escape($Version))`"") {
    $code = [int][regex]::Match($text, 'versionCode = (\d+)').Groups[1].Value + 1
    $text = $text -replace 'versionCode = \d+', "versionCode = $code" -replace 'versionName = "[^"]+"', "versionName = `"$Version`""
    [IO.File]::WriteAllText($file, $text)
}
& .\gradlew.bat :core:test :app:assembleRelease; if ($LASTEXITCODE) { throw 'Збірка не вдалася' }
$apk = Join-Path $PSScriptRoot "app\build\outputs\apk\release\chytanka-$Version.apk"
Copy-Item app\build\outputs\apk\release\app-release.apk $apk -Force
git add app/build.gradle.kts; git diff --cached --quiet; if ($LASTEXITCODE) { git commit -m "Версія $Version"; if ($LASTEXITCODE) { throw 'Коміт не вдався' } }
git push; if ($LASTEXITCODE) { throw 'git push не вдався' }
gh release create "v$Version" $apk --title "Читанка $Version" --notes $Notes; if ($LASTEXITCODE) { throw 'Реліз не створено' }
