#!/bin/bash
#
# Overlay — 一键环境初始化 & 构建脚本
# 用法:  chmod +x setup.sh && ./setup.sh
#

set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

echo "============================================"
echo "  Overlay — Android 项目初始化"
echo "============================================"
echo ""

# ─── 1. 检查 Java ──────────────────────────────────
echo "▶ 检查 JDK..."
if command -v java &>/dev/null; then
    JAVA_VER=$(java -version 2>&1 | head -1 | sed 's/.*version "\(.*\)\.\(.*\)\..*"/\1.\2/')
    echo "   JDK 版本: $JAVA_VER"
    # 需要 JDK 17+
    MAJOR=$(echo "$JAVA_VER" | cut -d. -f1)
    if [ "$MAJOR" -lt 17 ]; then
        echo "   ❌ JDK 版本 < 17，请安装 JDK 17+"
        echo "   安装命令: sudo apt install openjdk-17-jdk"
        exit 1
    fi
else
    echo "   ❌ 未找到 Java，正在安装..."
    sudo apt update -qq && sudo apt install -y -qq openjdk-17-jdk
    echo "   已安装 OpenJDK 17"
fi

# ─── 2. 检查 Android SDK ───────────────────────────
echo ""
echo "▶ 检查 Android SDK..."
AUTO_SDK="$HOME/Android/Sdk"
if [ -z "$ANDROID_HOME" ] && [ -z "$ANDROID_SDK_ROOT" ]; then
    if [ -d "$AUTO_SDK" ]; then
        export ANDROID_HOME="$AUTO_SDK"
        echo "   发现: $ANDROID_HOME"
    else
        echo "   未找到 Android SDK，自动安装到 $AUTO_SDK ..."
        mkdir -p "$AUTO_SDK"
        cd "$AUTO_SDK"

        # 下载 commandline-tools
        CMDLINE_URL="https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
        CMDLINE_ZIP="commandlinetools.zip"
        echo "   下载 command-line tools..."
        wget -q --show-progress -O "$CMDLINE_ZIP" "$CMDLINE_URL"

        echo "   解压..."
        unzip -q "$CMDLINE_ZIP"
        rm "$CMDLINE_ZIP"

        mkdir -p cmdline-tools/latest
        mv cmdline-tools/* cmdline-tools/latest/ 2>/dev/null || true
        # 修正结构: 需要 cmdline-tools/latest/bin/sdkmanager
        SDKMANAGER="$AUTO_SDK/cmdline-tools/latest/bin/sdkmanager"
        echo "   接受许可..."
        yes | "$SDKMANAGER" --sdk_root="$AUTO_SDK" --licenses > /dev/null 2>&1 || true

        echo "   安装 build-tools;34.0.0, platforms;android-34 ..."
        yes | "$SDKMANAGER" --sdk_root="$AUTO_SDK" \
            "build-tools;34.0.0" \
            "platforms;android-34" > /dev/null

        export ANDROID_HOME="$AUTO_SDK"
        echo "   ✅ Android SDK 已安装到 $AUTO_SDK"
    fi
else
    export ANDROID_HOME="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
    echo "   已设置: ANDROID_HOME=$ANDROID_HOME"
fi

cd "$SCRIPT_DIR"

# ─── 3. 生成 local.properties ──────────────────────
echo ""
echo "▶ 生成 local.properties..."
echo "sdk.dir=$ANDROID_HOME" > local.properties
echo "   ✅ local.properties 已创建"

# ─── 4. 下载 Gradle Wrapper ──────────────────────
echo ""
echo "▶ 设置 Gradle Wrapper..."
GRADLE_VERSION="8.5"

# 清理无效的 0 字节 jar 文件
if [ -f "gradle/wrapper/gradle-wrapper.jar" ] && [ ! -s "gradle/wrapper/gradle-wrapper.jar" ]; then
    echo "   清理无效的 gradle-wrapper.jar（0 字节）..."
    rm -f "gradle/wrapper/gradle-wrapper.jar"
fi

if [ ! -f "gradlew" ]; then
    if command -v gradle &>/dev/null; then
        gradle wrapper --gradle-version=${GRADLE_VERSION}
    else
        echo "   下载 Gradle Wrapper（~60KB）..."
        mkdir -p "gradle/wrapper"

        # 多镜像源下载 gradle-wrapper.jar（仅 ~60KB，无需全量 zip）
        JAR_DOWNLOADED=false

        # 第一轮：直接下载 gradle-wrapper.jar（仅 ~60KB）
        for url in \
            "https://cdn.jsdelivr.net/gh/gradle/gradle@v${GRADLE_VERSION}/gradle/wrapper/gradle-wrapper.jar" \
            "https://raw.githubusercontent.com/gradle/gradle/v${GRADLE_VERSION}/gradle/wrapper/gradle-wrapper.jar"
        do
            echo "   尝试: $url"
            if wget -q --timeout=30 --tries=2 -O "gradle/wrapper/gradle-wrapper.jar" "$url" 2>/dev/null; then
                if [ -s "gradle/wrapper/gradle-wrapper.jar" ]; then
                    JAR_DOWNLOADED=true
                    echo "   ✅ gradle-wrapper.jar 下载完成"
                    break
                fi
            fi
        done

        # 第二轮：绕过 SSL 验证（证书问题兼容）
        if [ "$JAR_DOWNLOADED" != true ]; then
            echo "   重试（绕过 SSL 证书验证）..."
            for url in \
                "https://cdn.jsdelivr.net/gh/gradle/gradle@v${GRADLE_VERSION}/gradle/wrapper/gradle-wrapper.jar" \
                "https://raw.githubusercontent.com/gradle/gradle/v${GRADLE_VERSION}/gradle/wrapper/gradle-wrapper.jar"
            do
                if wget -q --no-check-certificate --timeout=30 --tries=2 \
                    -O "gradle/wrapper/gradle-wrapper.jar" "$url" 2>/dev/null; then
                    if [ -s "gradle/wrapper/gradle-wrapper.jar" ]; then
                        JAR_DOWNLOADED=true
                        echo "   ✅ gradle-wrapper.jar 下载完成"
                        break
                    fi
                fi
            done
        fi

        # 第三轮（最后手段）：从国内 Gradle 镜像下载发行版，从中提取 wrapper jar
        if [ "$JAR_DOWNLOADED" != true ]; then
            echo "   从国内 Gradle 镜像下载并提取 wrapper jar..."
            for mirror in \
                "https://mirrors.cloud.tencent.com/gradle/gradle-${GRADLE_VERSION}-bin.zip" \
                "https://mirrors.aliyun.com/gradle/gradle-${GRADLE_VERSION}-bin.zip"
            do
                DIST_ZIP="/tmp/gradle-${GRADLE_VERSION}-bin.zip"
                echo "   下载: $mirror"
                if wget -q --timeout=120 --tries=2 -O "$DIST_ZIP" "$mirror"; then
                    # 发行版中包含 lib/gradle-wrapper-*.jar，解压后重命名即为所需的 bootstrap jar
                    unzip -q -o "$DIST_ZIP" \
                        "gradle-${GRADLE_VERSION}/lib/gradle-wrapper-${GRADLE_VERSION}.jar" \
                        -d "/tmp/" 2>/dev/null
                    if [ -f "/tmp/gradle-${GRADLE_VERSION}/lib/gradle-wrapper-${GRADLE_VERSION}.jar" ]; then
                        cp "/tmp/gradle-${GRADLE_VERSION}/lib/gradle-wrapper-${GRADLE_VERSION}.jar" \
                            "gradle/wrapper/gradle-wrapper.jar"
                        if [ -s "gradle/wrapper/gradle-wrapper.jar" ]; then
                            JAR_DOWNLOADED=true
                            echo "   ✅ gradle-wrapper.jar 已从发行版提取"
                            rm -f "$DIST_ZIP"
                            rm -rf "/tmp/gradle-${GRADLE_VERSION}"
                            break
                        fi
                    fi
                    rm -f "$DIST_ZIP"
                fi
            done
        fi

        if [ "$JAR_DOWNLOADED" != true ]; then
            echo "   ❌ 所有下载方式均失败，请手动放置 gradle-wrapper.jar："
            echo ""
            echo "   方法一：从 jsDelivr CDN 下载（推荐，国内可访问）"
            echo "       curl -L -o gradle/wrapper/gradle-wrapper.jar \\"
            echo "         https://cdn.jsdelivr.net/gh/gradle/gradle@v${GRADLE_VERSION}/gradle/wrapper/gradle-wrapper.jar"
            echo ""
            echo "   方法二：安装 Gradle 后重新运行"
            echo "       sudo apt install gradle"
            echo "       gradle wrapper --gradle-version=${GRADLE_VERSION}"
            echo ""
            echo "   方法三：从国内镜像下载完整发行版后提取"
            echo "       wget https://mirrors.cloud.tencent.com/gradle/gradle-${GRADLE_VERSION}-bin.zip"
            echo "       unzip -p gradle-${GRADLE_VERSION}-bin.zip \\"
            echo "         gradle-${GRADLE_VERSION}/lib/gradle-wrapper-${GRADLE_VERSION}.jar \\"
            echo "         > gradle/wrapper/gradle-wrapper.jar"
            echo ""
            exit 1
        fi

        # 创建 gradlew 脚本
        cat > "gradlew" << 'GRADLEW_EOF'
#!/bin/sh

DEFAULT_JVM_OPTS='"-Xmx64m" "-Xms64m"'

APP_NAME="Gradle"
APP_BASE_NAME=$(basename "$0")

# Resolve links
PRG="$0"
while [ -h "$PRG" ]; do
    ls=$(ls -ld -- "$PRG")
    link=$(expr "$ls" : '.*-> \(.*\)$')
    if expr "$link" : '/.*' > /dev/null; then
        PRG="$link"
    else
        PRG=$(dirname "$PRG")/"$link"
    fi
done

SAVED="$(pwd)"
cd "$(dirname "$PRG")/" >/dev/null
APP_HOME="$(pwd -P)"
cd "$SAVED" >/dev/null

CLASSPATH=$APP_HOME/gradle/wrapper/gradle-wrapper.jar

# Determine the Java command
if [ -n "$JAVA_HOME" ]; then
    JAVACMD="$JAVA_HOME/bin/java"
else
    JAVACMD="java"
fi

# Execute
exec "$JAVACMD" $DEFAULT_JVM_OPTS $JAVA_OPTS \
    -classpath "$CLASSPATH" \
    org.gradle.wrapper.GradleWrapperMain "$@"
GRADLEW_EOF
        chmod +x gradlew
    fi
    echo "   ✅ Gradle Wrapper 已就绪"
else
    echo "   gradlew 已存在，跳过"
fi

# ─── 5. 构建 ──────────────────────────────────────
echo ""
echo "▶ 构建项目..."
./gradlew assembleDebug

echo ""
echo "============================================"
echo "  ✅ 构建完成！"
echo "  APK 路径: app/build/outputs/apk/debug/app-debug.apk"
echo "============================================"
echo ""
echo "  安装到手机: adb install app/build/outputs/apk/debug/app-debug.apk"
echo ""
