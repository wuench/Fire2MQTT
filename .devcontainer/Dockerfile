FROM mcr.microsoft.com/devcontainers/base:debian

# Deterministic toolchain, no third-party features (same pattern as the
# ha-wear-dev build box). Fire2MQTT has two halves that must both build
# locally: the Gradle/Android APK (apk/) and the Python HA custom component.
ARG ANDROID_HOME=/usr/local/android-sdk
ARG CMDLINE_TOOLS=13114758
ARG GRADLE_VERSION=9.5.1

RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      openjdk-21-jdk-headless \
      python3 python3-venv python3-pip python3-dev \
      unzip wget ca-certificates usbutils tmux \
 && apt-get clean && rm -rf /var/lib/apt/lists/*

# jvmToolchain(17): Debian trixie's feed carries only openjdk-21/25 — 17 was
# dropped. Temurin 17 from the official Adoptium API (verified HTTP 200 on
# 2026-12-27, resolves to 17.0.21+2) under /usr/lib/jvm, where Gradle's
# toolchain scan discovers it like any Debian JDK. JDK 21 stays on apt as
# the Gradle launcher, matching CI.
RUN mkdir -p /usr/lib/jvm/temurin-17 \
 && wget -q -O /tmp/jdk17.tar.gz "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse" \
 && tar -xzf /tmp/jdk17.tar.gz -C /usr/lib/jvm/temurin-17 --strip-components=1 \
 && rm -f /tmp/jdk17.tar.gz \
 && /usr/lib/jvm/temurin-17/bin/java -version 2>&1 | head -1

# Gradle runs on JDK 21 (matches CI); the Kotlin jvmToolchain(17) resolves
# from the preinstalled JDK 17 in /usr/lib/jvm (same layout CI relies on).
ENV JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
ENV ANDROID_HOME=$ANDROID_HOME
ENV PATH="$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools"

# compileSdk is 37 (core/material 1.19+ need API 37); build-tools 36+37 cover
# the AGP 9.x defaults around it.
RUN mkdir -p "$ANDROID_HOME/cmdline-tools" \
 && wget -q "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS}_latest.zip" -O /tmp/cmdline.zip \
 && unzip -q /tmp/cmdline.zip -d /tmp \
 && mv /tmp/cmdline-tools "$ANDROID_HOME/cmdline-tools/latest" \
 && rm -f /tmp/cmdline.zip \
 && yes | sdkmanager --licenses >/dev/null \
 && sdkmanager --install "platform-tools" "platforms;android-37.0" "build-tools;36.0.0" "build-tools;37.0.0" \
 && chown -R vscode:vscode "$ANDROID_HOME"

# System Gradle matches the repo wrapper (apk/gradle/wrapper) so bare `gradle`
# and `./gradlew` behave identically.
RUN wget -q "https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip" -O /tmp/gradle.zip \
 && unzip -q /tmp/gradle.zip -d /opt \
 && ln -s "/opt/gradle-${GRADLE_VERSION}/bin/gradle" /usr/local/bin/gradle \
 && rm -f /tmp/gradle.zip

USER vscode