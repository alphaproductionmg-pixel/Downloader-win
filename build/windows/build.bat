@echo off
REM ============================================================
REM  1DM Win - Construction de l'installateur Windows
REM  Requiert : Python 3.11+ et Inno Setup 6 (https://jrsoftware.org)
REM  Usage : double-cliquer sur ce fichier, ou  build.bat
REM ============================================================
setlocal
cd /d "%~dp0..\.."

echo [1/4] Installation des dependances...
python -m pip install --upgrade pip || goto :error
python -m pip install -r requirements.txt -r requirements-build.txt || goto :error

echo [2/4] Construction de l'executable (PyInstaller)...
python -m PyInstaller --noconfirm --clean build\windows\DownloaderWin.spec || goto :error

echo [3/4] Creation de l'installateur (Inno Setup)...
set ISCC=%ProgramFiles(x86)%\Inno Setup 6\ISCC.exe
if not exist "%ISCC%" set ISCC=%ProgramFiles%\Inno Setup 6\ISCC.exe
if not exist "%ISCC%" (
  echo Inno Setup 6 introuvable - installez-le depuis https://jrsoftware.org/isdl.php
  echo L'executable portable reste disponible dans dist\1DMWin\1DMWin.exe
  goto :done
)
"%ISCC%" build\windows\setup.iss || goto :error

:done
echo.
echo Termine.
echo  - Portable : dist\1DMWin\1DMWin.exe
echo  - Installateur : dist\1DMWin-Setup.exe
pause
exit /b 0

:error
echo.
echo ERREUR pendant la construction.
pause
exit /b 1
