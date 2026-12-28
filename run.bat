@echo off
rem Builds and runs Aria on Windows with nothing but a JDK 21+.
cd /d %~dp0
if not exist out mkdir out
powershell -NoProfile -Command "javac -d out (Get-ChildItem -Recurse src\main\java -Filter *.java).FullName; Copy-Item -Recurse -Force src\main\resources\* out\"
if errorlevel 1 (
  echo.
  echo Build failed. Check that JDK 21+ is installed: java -version
  pause
  exit /b 1
)
if defined PORT (echo Open http://localhost:%PORT% in Chrome) else (echo Open http://localhost:8080 in Chrome)
java -cp out com.aura.aria.Main
pause
