@echo off
setlocal EnableExtensions
chcp 65001 >NUL

set "ROOT_DIR=%~dp0"
if "%ROOT_DIR:~-1%"=="\" set "ROOT_DIR=%ROOT_DIR:~0,-1%"
set "PENDING_ROOT=%ROOT_DIR%\dist_pending"
set "PENDING_DIR=%PENDING_ROOT%\SingTun"
set "BUILD_PENDING=%ROOT_DIR%\build_pending"
set "DIST_DIR=%ROOT_DIR%\dist\SingTun"

if not exist "%PENDING_DIR%\SingTun.exe" (
  echo [HATA] Guncellenecek kaynak bulunamadi: "%PENDING_DIR%\SingTun.exe"
  echo Eski surum baslatilmadi.
  pause
  exit /b 1
)

:ensure_closed
set "SINGTUN_UP=0"
set "SINGBOX_UP=0"
tasklist /FI "IMAGENAME eq SingTun.exe" 2>NUL | find /I "SingTun.exe" >NUL
if "%ERRORLEVEL%"=="0" set "SINGTUN_UP=1"
tasklist /FI "IMAGENAME eq sing-box.exe" 2>NUL | find /I "sing-box.exe" >NUL
if "%ERRORLEVEL%"=="0" set "SINGBOX_UP=1"

if "%SINGTUN_UP%"=="0" if "%SINGBOX_UP%"=="0" goto do_copy

echo Acik SingTun / sing-box surecleri kapatiliyor...
if "%SINGTUN_UP%"=="1" taskkill /IM SingTun.exe /T >NUL 2>&1
ping -n 3 127.0.0.1 >NUL

tasklist /FI "IMAGENAME eq SingTun.exe" 2>NUL | find /I "SingTun.exe" >NUL
if "%ERRORLEVEL%"=="0" taskkill /F /IM SingTun.exe /T >NUL 2>&1
tasklist /FI "IMAGENAME eq sing-box.exe" 2>NUL | find /I "sing-box.exe" >NUL
if "%ERRORLEVEL%"=="0" taskkill /F /IM sing-box.exe /T >NUL 2>&1
ping -n 2 127.0.0.1 >NUL

set "STILL_OPEN=0"
tasklist /FI "IMAGENAME eq SingTun.exe" 2>NUL | find /I "SingTun.exe" >NUL
if "%ERRORLEVEL%"=="0" set "STILL_OPEN=1"
tasklist /FI "IMAGENAME eq sing-box.exe" 2>NUL | find /I "sing-box.exe" >NUL
if "%ERRORLEVEL%"=="0" set "STILL_OPEN=1"

if "%STILL_OPEN%"=="1" (
  echo [UYARI] SingTun.exe veya sing-box.exe kapatilamadi ^(Yonetici yetkisi gerekebilir^).
  echo Sag alt sistem tepsisinden "Cikis" yaptiktan sonra bir tusa basin...
  pause >NUL
  goto ensure_closed
)

:do_copy
echo Yeni dosyalar kopyalaniyor ^(data ve runtime korunuyor^)...
robocopy "%PENDING_DIR%" "%DIST_DIR%" /E /IS /IT /R:3 /W:1 /XD data runtime
set "RC=%ERRORLEVEL%"

if %RC% GEQ 8 (
  echo.
  echo [HATA] Dosya kopyalama basarisiz oldu ^(robocopy hata kodu: %RC%^).
  echo Eski SingTun.exe kilitli veya bozulmus olabilir; yeni surum baslatilmadi!
  pause
  exit /b %RC%
)

if not exist "%DIST_DIR%\SingTun.exe" (
  echo.
  echo [HATA] Kopyalama sonrasi "%DIST_DIR%\SingTun.exe" dogrulanamadi.
  pause
  exit /b 1
)

if exist "%PENDING_ROOT%" rmdir /S /Q "%PENDING_ROOT%"
if exist "%BUILD_PENDING%" rmdir /S /Q "%BUILD_PENDING%"
echo Guncelleme basariyla tamamlandi ^(robocopy kodu: %RC%^). Yeni SingTun baslatiliyor...
start "" "%DIST_DIR%\SingTun.exe"
exit /b 0
