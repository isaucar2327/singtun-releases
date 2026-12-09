@echo off
setlocal EnableExtensions EnableDelayedExpansion
chcp 65001 >NUL
title SingTun Kurulum ve Baslatici

set "SINGTUN_APP_DIR=%~dp0"
if "%SINGTUN_APP_DIR:~-1%"=="\" set "SINGTUN_APP_DIR=%SINGTUN_APP_DIR:~0,-1%"
set "SINGTUN_EXE=%SINGTUN_APP_DIR%\SingTun.exe"
set "SINGTUN_DLL=%SINGTUN_APP_DIR%\_internal\pythonnet\runtime\Python.Runtime.dll"

echo ============================================================
echo   SingTun Windows - Onkosul Kontrolu ve Baslatici
echo ============================================================
echo.

if not exist "%SINGTUN_EXE%" (
  echo [HATA] SingTun.exe bulunamadi!
  echo Lutfen once ZIP arsivini normal bir klasore cikarin ve
  echo Kur-Baslat.bat dosyasini o klasorun icinden calistirin.
  echo.
  pause
  exit /b 1
)

if not exist "%SINGTUN_DLL%" (
  echo [UYARI] "_internal\pythonnet\runtime\Python.Runtime.dll" eksik gorunuyor.
  echo ZIP dosyasinin eksiksiz cikarildigindan emin olun.
  echo.
)

echo [1/4] Klasordeki dosyalarin Windows guvenlik kilidi kaldiriliyor...
powershell -NoProfile -ExecutionPolicy Bypass -Command "Get-ChildItem -LiteralPath $env:SINGTUN_APP_DIR -Recurse -File -ErrorAction SilentlyContinue | Unblock-File -ErrorAction SilentlyContinue"
echo       Tamamlandi.
echo.

set "HAS_WINGET=0"
where winget >NUL 2>&1
if "%ERRORLEVEL%"=="0" set "HAS_WINGET=1"

set "PREREQ_WARN=0"

echo [2/4] Sistem onkosullari denetleniyor...
echo.
call :check_webview2
call :check_vcredist
call :check_dotnet

echo.
echo [3/4] Masaustu kisayolu
set "CREATE_SC=E"
set /p "CREATE_SC=      Masaustune SingTun kisayolu olusturulsun mu? [E/H] (Varsayilan: E): "
if /I "%CREATE_SC%"=="E" call :make_shortcut
if /I "%CREATE_SC%"=="EVET" call :make_shortcut
if /I "%CREATE_SC%"=="Y" call :make_shortcut
if /I not "%CREATE_SC%"=="E" if /I not "%CREATE_SC%"=="EVET" if /I not "%CREATE_SC%"=="Y" (
  echo       Masaustu kisayolu atlandi.
)

echo.
if "%PREREQ_WARN%"=="1" (
  echo [NOT] Bazi onkosullar otomatik kurulamadi. Yukaridaki resmi linklerden
  echo       kurulum yaptiktan sonra SingTun.exe uygulamasini tekrar acabilirsiniz.
  echo.
)

echo [4/4] SingTun baslatiliyor...
if /I "%~1"=="--check-only" (
  echo       [--check-only] Test modu: SingTun.exe baslatilmadi.
  exit /b 0
)

start "" "%SINGTUN_EXE%"

if "%PREREQ_WARN%"=="1" pause
exit /b 0


:check_webview2
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ok = $false; foreach ($p in @('HKLM:\SOFTWARE\WOW6432Node\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}','HKLM:\SOFTWARE\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}','HKCU:\SOFTWARE\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}')) { if (Test-Path $p) { $pv = (Get-ItemProperty -Path $p -Name pv -ErrorAction SilentlyContinue).pv; if ($pv -and $pv -ne '0.0.0.0') { Write-Host ('      [OK] Microsoft Edge WebView2 Runtime (' + $pv + ')'); $ok = $true; break } } }; if (-not $ok) { exit 1 }"
if "%ERRORLEVEL%"=="0" exit /b 0

echo       [EKSIK] Microsoft Edge WebView2 Runtime bulunamadi. Kuruluyor...
set "WV2_OK=0"
if "%HAS_WINGET%"=="1" (
  winget install --id Microsoft.EdgeWebView2Runtime --exact --accept-source-agreements --accept-package-agreements --silent
  if "!ERRORLEVEL!"=="0" set "WV2_OK=1"
)
if "%WV2_OK%"=="0" (
  echo       Resmi Microsoft yukleyici indiriliyor...
  powershell -NoProfile -ExecutionPolicy Bypass -Command "try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; $out = Join-Path $env:TEMP 'MicrosoftEdgeWebview2Setup.exe'; Invoke-WebRequest -Uri 'https://go.microsoft.com/fwlink/p/?LinkId=2124703' -OutFile $out -UseBasicParsing; $p = Start-Process -FilePath $out -ArgumentList '/silent','/install' -Wait -PassThru; exit $p.ExitCode } catch { exit 1 }"
  if "!ERRORLEVEL!"=="0" set "WV2_OK=1"
)
if "%WV2_OK%"=="1" (
  echo       [OK] Microsoft Edge WebView2 Runtime kuruldu.
) else (
  echo       [UYARI] WebView2 otomatik kurulamadi. Resmi indirme linki:
  echo               https://go.microsoft.com/fwlink/p/?LinkId=2124703
  set "PREREQ_WARN=1"
)
exit /b 0


:check_vcredist
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ok = $false; foreach ($p in @('HKLM:\SOFTWARE\Microsoft\VisualStudio\14.0\VC\Runtimes\x64','HKLM:\SOFTWARE\WOW6432Node\Microsoft\VisualStudio\14.0\VC\Runtimes\x64')) { if (Test-Path $p) { $prop = Get-ItemProperty -Path $p -ErrorAction SilentlyContinue; if ($prop.Installed -eq 1) { Write-Host ('      [OK] Visual C++ 2015-2022 Redistributable x64 (' + $prop.Version + ')'); $ok = $true; break } } }; if (-not $ok) { exit 1 }"
if "%ERRORLEVEL%"=="0" exit /b 0

echo       [EKSIK] Visual C++ 2015-2022 Redistributable ^(x64^) bulunamadi. Kuruluyor...
set "VC_OK=0"
if "%HAS_WINGET%"=="1" (
  winget install --id Microsoft.VCRedist.2015+.x64 --exact --accept-source-agreements --accept-package-agreements --silent
  if "!ERRORLEVEL!"=="0" set "VC_OK=1"
)
if "%VC_OK%"=="0" (
  echo       Resmi Microsoft yukleyici indiriliyor...
  powershell -NoProfile -ExecutionPolicy Bypass -Command "try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; $out = Join-Path $env:TEMP 'vc_redist.x64.exe'; Invoke-WebRequest -Uri 'https://aka.ms/vs/17/release/vc_redist.x64.exe' -OutFile $out -UseBasicParsing; $p = Start-Process -FilePath $out -ArgumentList '/install','/passive','/norestart' -Wait -PassThru; if ($p.ExitCode -eq 0 -or $p.ExitCode -eq 3010) { exit 0 } else { exit 1 } } catch { exit 1 }"
  if "!ERRORLEVEL!"=="0" set "VC_OK=1"
)
if "%VC_OK%"=="1" (
  echo       [OK] Visual C++ 2015-2022 Redistributable ^(x64^) kuruldu.
) else (
  echo       [UYARI] Visual C++ Redistributable otomatik kurulamadi. Resmi indirme linki:
  echo               https://aka.ms/vs/17/release/vc_redist.x64.exe
  set "PREREQ_WARN=1"
)
exit /b 0


:check_dotnet
powershell -NoProfile -ExecutionPolicy Bypass -Command "$rel = (Get-ItemProperty -Path 'HKLM:\SOFTWARE\Microsoft\NET Framework Setup\NDP\v4\Full' -Name Release -ErrorAction SilentlyContinue).Release; if ($rel -ge 528040) { $ver = if ($rel -ge 533320) { '4.8.1+' } else { '4.8' }; Write-Host ('      [OK] .NET Framework ' + $ver + ' (Release ' + $rel + ')'); exit 0 } else { exit 1 }"
if "%ERRORLEVEL%"=="0" exit /b 0

echo       [EKSIK] .NET Framework 4.8+ bulunamadi. Resmi Microsoft yukleyici indiriliyor...
powershell -NoProfile -ExecutionPolicy Bypass -Command "try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; $out = Join-Path $env:TEMP 'ndp48-web.exe'; Invoke-WebRequest -Uri 'https://go.microsoft.com/fwlink/?linkid=2088631' -OutFile $out -UseBasicParsing; $p = Start-Process -FilePath $out -ArgumentList '/passive','/norestart' -Wait -PassThru; if ($p.ExitCode -eq 0 -or $p.ExitCode -eq 3010) { exit 0 } else { exit 1 } } catch { exit 1 }"
if "%ERRORLEVEL%"=="0" (
  echo       [OK] .NET Framework 4.8 kuruldu.
) else (
  echo       [UYARI] .NET Framework 4.8 otomatik kurulamadi. Resmi indirme sayfasi:
  echo               https://dotnet.microsoft.com/download/dotnet-framework/net48
  set "PREREQ_WARN=1"
)
exit /b 0


:make_shortcut
powershell -NoProfile -ExecutionPolicy Bypass -Command "$desktop = [Environment]::GetFolderPath('Desktop'); $lnk = Join-Path $desktop 'SingTun.lnk'; $ico = Join-Path $env:SINGTUN_APP_DIR '_internal\ui\singtun.ico'; if (-not (Test-Path $ico)) { $ico = $env:SINGTUN_EXE }; $ws = New-Object -ComObject WScript.Shell; $sc = $ws.CreateShortcut($lnk); $sc.TargetPath = $env:SINGTUN_EXE; $sc.WorkingDirectory = $env:SINGTUN_APP_DIR; $sc.IconLocation = ($ico + ',0'); $sc.Description = 'SingTun - TUN Koruma'; $sc.Save(); Write-Host ('      [OK] Kisayol olusturuldu: ' + $lnk)"
if not "%ERRORLEVEL%"=="0" (
  echo       [UYARI] Masaustu kisayolu olusturulamadi.
)
exit /b 0
