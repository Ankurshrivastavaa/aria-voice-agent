@echo off
cd /d %~dp0
if not exist out-test mkdir out-test
powershell -NoProfile -Command "javac -d out-test (Get-ChildItem -Recurse src\main\java,src\test\java -Filter *.java).FullName"
set CALL_LOG_FILE=%TEMP%\aria-test-calls.jsonl
java -cp out-test com.aura.aria.AriaEngineTest
pause
