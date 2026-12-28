@echo off
rem Windows wrapper: forwards to run-selftests.sh via Git Bash (requires bash on PATH).
rem Usage: tools\selftest\run-selftests.bat [--tag fast|full] [--module aiagent/common] ...
bash "%~dp0run-selftests.sh" %*
