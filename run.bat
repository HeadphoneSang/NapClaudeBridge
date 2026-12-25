@echo off
chcp 65001 >nul
cd /d "%~dp0"
if not exist "target\cc-napcat.jar" (
    echo 正在构建 cc-napcat.jar ^(mvn -DskipTests package^)...
    call mvn -q -DskipTests package
    if errorlevel 1 (
        echo 构建失败，请检查 JDK 21 和 Maven 是否已安装、网络能否访问 Maven Central。
        pause
        exit /b 1
    )
)
java -jar target\cc-napcat.jar --config config.properties
pause
