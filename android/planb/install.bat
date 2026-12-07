@echo off
rem SPDX-License-Identifier: MIT
setlocal DisableDelayedExpansion
set "HERE=%~dp0"
set "PAYLOAD=%~dp0payload"
set "STAGE=/data/local/tmp/sps-planb-install"
set "SERIAL="
set "CONNECT="
set "COMMAND=install"
if defined ADB goto adb_selected
if exist "%HERE%platform-tools\adb.exe" set "ADB=%HERE%platform-tools\adb.exe"
if defined ADB goto adb_selected
if defined ANDROID_HOME if exist "%ANDROID_HOME%\platform-tools\adb.exe" set "ADB=%ANDROID_HOME%\platform-tools\adb.exe"
if defined ADB goto adb_selected
if defined ANDROID_SDK_ROOT if exist "%ANDROID_SDK_ROOT%\platform-tools\adb.exe" set "ADB=%ANDROID_SDK_ROOT%\platform-tools\adb.exe"
if defined ADB goto adb_selected
where adb.exe >nul 2>&1
if errorlevel 1 goto no_adb
set "ADB=adb.exe"
:adb_selected
if "%~1"=="" goto select_device
if "%~1"=="--serial" goto serial_arg
if "%~1"=="-s" goto serial_arg
if "%~1"=="--connect" goto connect_arg
if "%~1"=="--help" goto usage
if "%~1"=="-h" goto usage
set "COMMAND=%~1"
shift
goto select_device
:serial_arg
if "%~2"=="" goto bad_args
set "SERIAL=%~2"
shift
shift
goto adb_selected
:connect_arg
if "%~2"=="" goto bad_args
set "CONNECT=%~2"
shift
shift
goto adb_selected
:select_device
if not defined CONNECT goto list_device
"%ADB%" connect "%CONNECT%"
if errorlevel 1 goto failed
if not defined SERIAL set "SERIAL=%CONNECT%"
:list_device
if defined SERIAL goto ready
set "COUNT=0"
set "QUERY_FILE=%TEMP%\sps-planb-%RANDOM%-%RANDOM%.txt"
"%ADB%" devices > "%QUERY_FILE%"
if errorlevel 1 goto failed
for /f "usebackq skip=1 tokens=1,2" %%A in ("%QUERY_FILE%") do if "%%B"=="device" call :found_device "%%A"
del /q "%QUERY_FILE%"
if not "%COUNT%"=="1" goto multiple_devices
:ready
call :root_ready
if errorlevel 1 goto failed
if not exist "%PAYLOAD%\device-install.sh" goto missing_payload
"%ADB%" -s "%SERIAL%" shell "test ! -L /data/local/tmp/sps-planb-install && mkdir -p /data/local/tmp/sps-planb-install && chmod 700 /data/local/tmp/sps-planb-install"
if errorlevel 1 goto failed
"%ADB%" -s "%SERIAL%" push "%PAYLOAD%\." "%STAGE%/" >nul
if errorlevel 1 goto failed
if "%COMMAND%"=="install" goto do_install
if "%COMMAND%"=="repair" goto do_install
if "%COMMAND%"=="rollback" goto do_rollback
if "%COMMAND%"=="uninstall" goto do_uninstall
if "%COMMAND%"=="status" goto simple
if "%COMMAND%"=="start" goto simple
if "%COMMAND%"=="stop" goto simple
if "%COMMAND%"=="restart" goto simple
if "%COMMAND%"=="logs" goto do_logs
if "%COMMAND%"=="config-pull" goto do_pull
if "%COMMAND%"=="config-push" goto do_push
goto bad_args
:do_install
if not "%~1"=="" goto bad_args
call :device preflight
if errorlevel 1 goto failed
call :ensure_rw
if errorlevel 1 goto failed
"%ADB%" -s "%SERIAL%" install -r "%PAYLOAD%\app.apk"
if errorlevel 1 goto failed
call :device %COMMAND%
if errorlevel 1 goto install_failed
"%ADB%" -s "%SERIAL%" reboot
if errorlevel 1 goto failed
call :root_ready
if errorlevel 1 goto failed
rem Boot restores the default read-only mount; relabel only after remount.
call :ensure_rw
if errorlevel 1 goto failed
call :device activate
if errorlevel 1 goto verify_failed
echo Rebooting again to verify persistent labels and automatic startup...
"%ADB%" -s "%SERIAL%" reboot
if errorlevel 1 goto failed
call :root_ready
if errorlevel 1 goto failed
call :device verify
if errorlevel 1 goto verify_failed
echo Plan B installed. Perform receiver, audio and reboot acceptance on the device.
exit /b 0
:install_failed
call :device rollback
echo Installation failed. Inspect restoration output and the retained receipt.
exit /b 1
:verify_failed
call :ensure_rw
if errorlevel 1 goto failed
call :device rollback
echo Init verification failed. Do not mark this firmware supported.
exit /b 1
:do_rollback
call :ensure_rw
if errorlevel 1 goto failed
call :device rollback
exit /b %errorlevel%
:do_uninstall
set "CLEAN1=%~1"
set "CLEAN2=%~2"
set "CLEAN3=%~3"
if not "%~4"=="" goto bad_args
call :check_cleanup "%CLEAN1%"
if errorlevel 1 goto bad_args
call :check_cleanup "%CLEAN2%"
if errorlevel 1 goto bad_args
call :check_cleanup "%CLEAN3%"
if errorlevel 1 goto bad_args
call :ensure_rw
if errorlevel 1 goto failed
call :device uninstall %CLEAN1% %CLEAN2% %CLEAN3%
exit /b %errorlevel%
:simple
if not "%~1"=="" goto bad_args
call :device %COMMAND%
exit /b %errorlevel%
:do_logs
set "COMPONENT=%~1"
if not defined COMPONENT set "COMPONENT=supervisor"
if "%COMPONENT%"=="supervisor" goto valid_log
if "%COMPONENT%"=="install" goto valid_log
if "%COMPONENT%"=="sps" goto valid_log
if "%COMPONENT%"=="nqptp" goto valid_log
goto bad_args
:valid_log
if not "%~2"=="" goto bad_args
call :device logs %COMPONENT%
exit /b %errorlevel%
:do_pull
if "%~1"=="" goto bad_args
if not "%~2"=="" goto bad_args
"%ADB%" -s "%SERIAL%" exec-out /system/bin/sh "%STAGE%/device-install.sh" config-pull > "%~1.next"
if errorlevel 1 goto failed
move /y "%~1.next" "%~1" >nul
exit /b %errorlevel%
:do_push
if "%~1"=="" goto bad_args
if not "%~4"=="" goto bad_args
if not exist "%~1" goto bad_args
set "EXPECTED=%~2"
if not defined EXPECTED set "EXPECTED=current"
set "APPLY=%~3"
if not defined APPLY set "APPLY=no"
if not "%APPLY%"=="yes" if not "%APPLY%"=="no" goto bad_args
if "%EXPECTED%"=="current" goto hash_valid
rem findstr accepts only lower-case hex. Length must be exactly 64.
if "%EXPECTED:~63,1%"=="" goto bad_args
if not "%EXPECTED:~64,1%"=="" goto bad_args
echo(%EXPECTED%| findstr /r /x "[0-9a-f]*" >nul
if errorlevel 1 goto bad_args
:hash_valid
"%ADB%" -s "%SERIAL%" push "%~1" "%STAGE%/candidate.conf" >nul
if errorlevel 1 goto failed
call :device config-push %EXPECTED% %APPLY%
exit /b %errorlevel%
:found_device
set /a COUNT+=1 >nul
set "SERIAL=%~1"
exit /b 0
:root_ready
call :wait_link
if errorlevel 1 exit /b 1
set "DEVICE_UID="
set "QUERY_FILE=%TEMP%\sps-planb-%RANDOM%-%RANDOM%.txt"
"%ADB%" -s "%SERIAL%" shell id -u > "%QUERY_FILE%"
if errorlevel 1 exit /b 1
for /f "usebackq delims=" %%U in ("%QUERY_FILE%") do set "DEVICE_UID=%%U"
del /q "%QUERY_FILE%"
if "%DEVICE_UID%"=="0" exit /b 0
"%ADB%" -s "%SERIAL%" root
if errorlevel 1 exit /b 1
call :wait_link
if errorlevel 1 exit /b 1
set "DEVICE_UID="
set "QUERY_FILE=%TEMP%\sps-planb-%RANDOM%-%RANDOM%.txt"
"%ADB%" -s "%SERIAL%" shell id -u > "%QUERY_FILE%"
if errorlevel 1 exit /b 1
for /f "usebackq delims=" %%U in ("%QUERY_FILE%") do set "DEVICE_UID=%%U"
del /q "%QUERY_FILE%"
if "%DEVICE_UID%"=="0" exit /b 0
echo Root ADB is required.
exit /b 1
:wait_link
set "TRIES=0"
:wait_again
"%ADB%" -s "%SERIAL%" get-state 2>nul | findstr /x "device" >nul
if not errorlevel 1 exit /b 0
set /a TRIES+=1 >nul
if %TRIES% geq 180 exit /b 1
echo(%SERIAL%| findstr ":" >nul
if not errorlevel 1 "%ADB%" connect "%SERIAL%" >nul 2>&1
rem ping provides a bounded delay even when stdin is redirected.
ping -n 2 127.0.0.1 >nul
goto wait_again
:try_rw
"%ADB%" -s "%SERIAL%" remount
"%ADB%" -s "%SERIAL%" shell test -w /system/etc/init
if errorlevel 1 "%ADB%" -s "%SERIAL%" shell mount -o remount,rw /
"%ADB%" -s "%SERIAL%" shell test -w /system/etc/init
if errorlevel 1 exit /b 1
"%ADB%" -s "%SERIAL%" shell test -w /system/bin
if errorlevel 1 exit /b 1
"%ADB%" -s "%SERIAL%" shell test -w /vendor/etc/selinux
if errorlevel 1 "%ADB%" -s "%SERIAL%" shell mount -o remount,rw /vendor
"%ADB%" -s "%SERIAL%" shell test -w /vendor/etc/selinux
exit /b %errorlevel%
:ensure_rw
call :try_rw
if not errorlevel 1 exit /b 0
call :device restore-mounts
echo System is read-only; no verity adjustment, flashing or slot changes are performed.
exit /b 1
:device
"%ADB%" -s "%SERIAL%" shell /system/bin/sh "%STAGE%/device-install.sh" %*
exit /b %errorlevel%
:check_cleanup
if "%~1"=="" exit /b 0
if "%~1"=="--clear-config" exit /b 0
if "%~1"=="--clear-logs" exit /b 0
if "%~1"=="--clear-auth" exit /b 0
exit /b 1
:no_adb
echo Install Android platform-tools: https://developer.android.com/tools/releases/platform-tools
exit /b 1
:multiple_devices
"%ADB%" devices -l
echo Connect exactly one device or specify --serial.
exit /b 1
:missing_payload
echo Extract the complete ZIP, including payload.
exit /b 1
:bad_args
echo Invalid arguments. Use --help.
exit /b 1
:failed
echo Operation failed. No boot image fallback or SELinux disable is performed.
exit /b 1
:usage
echo Usage: install.bat [--serial SERIAL ^| --connect HOST:PORT] [install^|repair^|status^|start^|stop^|restart^|logs [COMPONENT]^|config-pull FILE^|config-push FILE [SHA256^|current] [yes^|no]^|uninstall [--clear-config] [--clear-logs] [--clear-auth]^|rollback]
exit /b 0
