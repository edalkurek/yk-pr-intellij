@echo off
chcp 65001 >nul
cd /d "%~dp0"
call :main > build-log.txt 2>&1
type build-log.txt
pause
exit /b

:main
echo [1/5] Paketleme - 2023.1 platformuna karsi derlenir (testler GitHub Actions ta calisir; yerelde Turkce karakterli yol yuzunden test siniflari bulunamiyor)
call gradlew.bat buildPlugin -x test --console=plain || goto :err
echo [2/5] Paket kopyalaniyor
copy /y build\distributions\yk-pr-intellij-1.9.0.zip . || goto :err
copy /y build\distributions\yk-pr-intellij-1.9.0.zip .. || goto :err
echo [3/5] Uzak depo cekiliyor ve yerel dal origin/main uzerine hizalaniyor (calisma kopyasi degismez)
git fetch origin || goto :err
git reset origin/main || goto :err
echo [4/5] Commit
git add gradle.properties README.md SPRINT_PLAN.md src paketle-ve-pushla-1.9.0.bat || goto :err
git add -f yk-pr-intellij-1.9.0.zip || goto :err
git commit -m "v1.9.0: bulgu dogrulama, artimli inceleme, metot baglami; VS Code ile tam uyum" || goto :err
git show --stat --format=%%h_%%s HEAD
echo [5/5] Push
git push origin main || goto :err
echo SONUC: TAMAM - GitHub Actions testlerini kontrol edin
exit /b 0
:err
echo SONUC: HATA
exit /b 1
