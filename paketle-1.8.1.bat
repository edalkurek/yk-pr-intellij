@echo off
chcp 65001 >nul
cd /d "%~dp0"
call :main > build-log.txt 2>&1
type build-log.txt
exit /b

:main
echo [1/4] Paketleme - 2023.1 platformuna karsi derlenir (testler GitHub Actions ta calisir; yerelde Turkce karakterli yol yuzunden test siniflari bulunamiyor)
call gradlew.bat buildPlugin -x test --console=plain || goto :err
echo [2/4] Paket kopyalaniyor
copy /y build\distributions\yk-pr-intellij-1.8.1.zip . || goto :err
copy /y build\distributions\yk-pr-intellij-1.8.1.zip .. || goto :err
echo [3/4] Commit
git add gradle.properties build.gradle.kts README.md src paketle-1.8.1.bat || goto :err
git add -f yk-pr-intellij-1.8.1.zip || goto :err
git commit -m "v1.8.1: IntelliJ 2023.1+ ve yeni surumlerle uyumluluk" || goto :err
echo [4/4] Push
git push origin main || goto :err
echo SONUC: TAMAM
exit /b 0
:err
echo SONUC: HATA
exit /b 1
