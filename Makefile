# Command-line build for the E46 Nav Android app - a thin wrapper around Gradle, so the
# app builds without opening Android Studio. Android Studio still works on the same
# folder as usual.
#
# Usage:
#   make            # this list of targets (same as make help)
#   make build      # build the debug APK: app/build/outputs/apk/debug/app-debug.apk
#   make install    # build + install on the connected phone (USB debugging on); pass
#                   #   DEVICE=<serial> if more than one is connected - see `make devices`
#   make run        # install + open the app on the phone
#   make uninstall  # remove the app from the phone
#   make test       # protocol unit tests (NavProtocolTest), on this computer
#   make lint       # Android lint report: app/build/reports/lint-results-debug.html
#   make logcat     # the app's log from the phone (tag E46Nav)
#   make crashlog   # after a crash or "app not responding": save the phone's full log,
#                   #   Android's ANR/crash reports and the Android version to crash/<time>/
#   make devices    # list connected phones
#   make version    # show the app version (version.properties)
#   make bump       # next patch version: 1.0.0 -> 1.0.1 (and the next version code);
#                   #   make bump-minor (1.0.0 -> 1.1.0), make bump-major (1.0.0 -> 2.0.0)
#   make keystore   # once: create the upload key for Google Play (keep it safe!)
#   make release    # signed App Bundle for Google Play + signed APK, into release/
#   make install-release # install the signed release APK on the phone (uninstalls the
#                   #   debug build first - the two are signed differently)
#   make diag-tables # copy the fault-code tables into app/src/main/assets/diag/ from
#                   #   DIAG_SRC (default ../eam-hardware/app-data/diag, CNEST's private repo).
#                   #   They're text from BMW's INPA files, so they aren't published here:
#                   #   without them the app still reads and clears faults, shown as codes.
#                   #   build, install and release run this first when DIAG_SRC exists.
#   make clean      # remove build output
#   make doctor     # show the JDK, Android SDK, Gradle and adb this Makefile found
#   make licenses   # accept the Android SDK licences (needed once before the first build)
#   make wrapper    # (re)create ./gradlew - done automatically on the first build
#   make help       # list these targets
#
# Needs: JDK 17 or newer, and the Android SDK. Both come with Android Studio, and are
# found in its usual places on macOS/Linux; otherwise set JDK=... / ANDROID_SDK=... (or
# JAVA_HOME / ANDROID_HOME). Gradle downloads the SDK packages the build needs
# (platform 35, build tools) by itself once the licences are accepted.

SHELL := /bin/bash
APP_ID := com.karunadheera.e46nav
GRADLE_VERSION := 8.11.1
APK := app/build/outputs/apk/debug/app-debug.apk

# --- JDK: Android Studio's bundled one first (always a version AGP supports), then
# JAVA_HOME, then macOS's java_home for 17+.
JDK ?= $(shell \
  for d in "/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
           "$$HOME/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
           /opt/android-studio/jbr "$$HOME/android-studio/jbr"; do \
    if [ -x "$$d/bin/java" ]; then echo "$$d"; exit 0; fi; done; \
  if [ -n "$$JAVA_HOME" ] && [ -x "$$JAVA_HOME/bin/java" ]; then echo "$$JAVA_HOME"; exit 0; fi; \
  /usr/libexec/java_home -v 17+ 2>/dev/null)
export JAVA_HOME := $(JDK)

# --- Android SDK
ANDROID_SDK ?= $(shell \
  for d in "$$ANDROID_HOME" "$$ANDROID_SDK_ROOT" "$$HOME/Library/Android/sdk" "$$HOME/Android/Sdk"; do \
    if [ -n "$$d" ] && [ -d "$$d" ]; then echo "$$d"; exit 0; fi; done)
export ANDROID_HOME := $(ANDROID_SDK)

ADB := $(if $(wildcard $(ANDROID_SDK)/platform-tools/adb),$(ANDROID_SDK)/platform-tools/adb,adb)
SDKMANAGER := $(firstword $(wildcard $(ANDROID_SDK)/cmdline-tools/latest/bin/sdkmanager \
                                     $(ANDROID_SDK)/cmdline-tools/*/bin/sdkmanager))
DEVICE ?=
ADB_DEV := $(ADB) $(if $(DEVICE),-s $(DEVICE))

GRADLEW := ./gradlew
DIAG_SRC ?= ../eam-hardware/app-data/diag
DIAG_DST := app/src/main/assets/diag
GRADLE_FLAGS ?= --console=plain

.PHONY: all build debug install run uninstall test lint logcat crashlog devices clean doctor \
        version bump bump-patch bump-minor bump-major keystore release install-release \
        licenses wrapper check-env diag-tables help

# Plain `make` lists the targets; `make build` (or `make all`) builds the APK.
.DEFAULT_GOAL := help

all: build
debug: build

# Fault-code tables (see make help): copied in when the private folder is there; a public
# checkout builds without them.
diag-tables:
	@if [ -d "$(DIAG_SRC)" ]; then \
	  mkdir -p $(DIAG_DST) && cp "$(DIAG_SRC)"/*.json $(DIAG_DST)/ && \
	  echo "Fault tables: $$(ls $(DIAG_DST)/*.json | wc -l | tr -d ' ') from $(DIAG_SRC)"; \
	else echo "Fault tables: none ($(DIAG_SRC) not found) - faults will show as codes"; fi

build: check-env $(GRADLEW) diag-tables
	$(GRADLEW) $(GRADLE_FLAGS) assembleDebug
	@echo "APK: $(APK)"

install: build
	$(ADB_DEV) install -r $(APK)

run: install
	$(ADB_DEV) shell am start -n $(APP_ID)/.MainActivity

uninstall:
	$(ADB_DEV) uninstall $(APP_ID)

test: check-env $(GRADLEW)
	$(GRADLEW) $(GRADLE_FLAGS) testDebugUnitTest

lint: check-env $(GRADLEW)
	$(GRADLEW) $(GRADLE_FLAGS) lintDebug
	@echo "Report: app/build/reports/lint-results-debug.html"

# The phone keeps only a few minutes of log by default; 16 MB per buffer keeps a drive's
# worth, so `make crashlog` afterwards still has what led up to a problem.
logcat:
	-@$(ADB_DEV) logcat -G 16M
	$(ADB_DEV) logcat -s E46Nav:V AndroidRuntime:E

# Everything needed to find out why the app crashed or stopped responding: the whole
# log (all buffers, not just E46Nav), and Android's own reports from its "dropbox" -
# for an ANR that includes what the app's main thread was doing at the time.
crashlog:
	-@$(ADB_DEV) logcat -G 16M
	@d=crash/$$(date +%Y%m%d-%H%M%S); mkdir -p $$d; \
	$(ADB_DEV) logcat -d -b all -v threadtime > $$d/logcat.txt; \
	for tag in data_app_anr data_app_crash system_app_anr system_app_crash system_server_crash \
	           system_server_watchdog system_server_anr SYSTEM_TOMBSTONE; do \
	  $(ADB_DEV) shell dumpsys dropbox --print $$tag > $$d/$$tag.txt 2>&1; \
	done; \
	$(ADB_DEV) shell getprop ro.build.version.release > $$d/android-version.txt; \
	$(ADB_DEV) shell getprop ro.product.model >> $$d/android-version.txt; \
	$(ADB_DEV) shell dumpsys package $(APP_ID) | grep -m1 versionName >> $$d/android-version.txt; \
	echo "Saved to $$d - send the whole folder."; ls -la $$d

devices:
	$(ADB) devices -l

# ---------------------------------------------------------------------------------------
# Versions and releases. version.properties holds VERSION_NAME (shown to users, e.g. 1.2.0)
# and VERSION_CODE (a plain number Google Play uses to order builds: every upload needs a
# higher one). make bump* raises both; make release builds whatever version is current.
VERSION_NAME := $(shell sed -n 's/^VERSION_NAME=//p' version.properties)
VERSION_CODE := $(shell sed -n 's/^VERSION_CODE=//p' version.properties)
RELEASE_DIR := release
RELEASE_BASE := $(RELEASE_DIR)/E46Nav-$(VERSION_NAME)-$(VERSION_CODE)
KEYSTORE := upload-keystore.jks

version:
	@echo "E46 Nav $(VERSION_NAME) (version code $(VERSION_CODE))"

# $(1): which part of MAJOR.MINOR.PATCH goes up; the parts after it start again at 0.
define bump_version
	@awk -F= -v part=$(1) 'BEGIN { OFS = "=" } \
	  /^VERSION_NAME=/ { n = split($$2, v, "."); for (i = n + 1; i <= 3; i++) v[i] = 0; \
	    if (part == "major") { v[1]++; v[2] = 0; v[3] = 0 } \
	    else if (part == "minor") { v[2]++; v[3] = 0 } else { v[3]++ } \
	    $$2 = v[1] "." v[2] "." v[3] } \
	  /^VERSION_CODE=/ { $$2 = $$2 + 1 } { print }' version.properties > version.properties.new
	@mv version.properties.new version.properties
	@echo "$(VERSION_NAME) ($(VERSION_CODE)) -> $$(sed -n 's/^VERSION_NAME=//p' version.properties) ($$(sed -n 's/^VERSION_CODE=//p' version.properties))"
endef

bump bump-patch:
	$(call bump_version,patch)
bump-minor:
	$(call bump_version,minor)
bump-major:
	$(call bump_version,major)

# The upload key: Google Play re-signs the app with its own key for users (Play App
# Signing); this one only proves uploads come from you. Lose it and Play support can
# reset it, but keep a backup of upload-keystore.jks and the password anyway. Both are
# git-ignored.
keystore: check-env
	@if [ -f keystore.properties ] || [ -f $(KEYSTORE) ]; then \
	  echo "keystore.properties / $(KEYSTORE) already exist - not overwriting."; exit 1; fi
	@echo "Creating the upload key $(KEYSTORE). Choose a password (6+ characters)."
	@read -r -s -p "Password: " pw; echo; read -r -s -p "Again: " pw2; echo; \
	if [ "$$pw" != "$$pw2" ] || [ $${#pw} -lt 6 ]; then echo "Passwords differ or are too short."; exit 1; fi; \
	echo "Now your name/organisation details for the key (any values are fine):"; \
	KS_PW="$$pw" "$(JDK)/bin/keytool" -genkeypair -keystore $(KEYSTORE) -alias upload \
	  -keyalg RSA -keysize 2048 -validity 10000 -storepass:env KS_PW -keypass:env KS_PW || exit 1; \
	umask 077; printf 'storeFile=%s\nstorePassword=%s\nkeyAlias=upload\nkeyPassword=%s\n' \
	  $(KEYSTORE) "$$pw" "$$pw" > keystore.properties; \
	echo "Done: $(KEYSTORE) + keystore.properties. Back both up somewhere safe."

release: check-env $(GRADLEW) diag-tables
	@if [ ! -f keystore.properties ]; then echo "No keystore.properties: run 'make keystore' once first."; exit 1; fi
	@if ! ls $(DIAG_DST)/*.json >/dev/null 2>&1; then \
	  echo "No fault tables in $(DIAG_DST): a release needs them (set DIAG_SRC=...)."; exit 1; fi
	@if [ -e $(RELEASE_BASE).aab ]; then \
	  echo "$(VERSION_NAME) ($(VERSION_CODE)) has already been built: $(RELEASE_BASE).aab"; \
	  echo "Run 'make bump' (or bump-minor / bump-major) for the next version."; exit 1; fi
	$(GRADLEW) $(GRADLE_FLAGS) clean testReleaseUnitTest bundleRelease assembleRelease
	@mkdir -p $(RELEASE_DIR)
	@cp app/build/outputs/bundle/release/app-release.aab $(RELEASE_BASE).aab
	@cp app/build/outputs/apk/release/app-release.apk $(RELEASE_BASE).apk
	@echo ""
	@echo "E46 Nav $(VERSION_NAME) (version code $(VERSION_CODE)):"
	@echo "  $(RELEASE_BASE).aab  - upload this to Google Play Console"
	@echo "  $(RELEASE_BASE).apk  - signed APK, to install directly (make install-release)"
	@echo "Next: commit, tag v$(VERSION_NAME), then 'make bump' before the next release."

install-release:
	@apk=$$(ls -t $(RELEASE_DIR)/*.apk 2>/dev/null | head -1); \
	if [ -z "$$apk" ]; then echo "No release APK yet: make release"; exit 1; fi; \
	echo "Installing $$apk (removing any debug build first: different signing key)"; \
	$(ADB_DEV) uninstall $(APP_ID) >/dev/null 2>&1; $(ADB_DEV) install $$apk

clean:
	@if [ -x $(GRADLEW) ] && [ -n "$(JDK)" ]; then $(GRADLEW) $(GRADLE_FLAGS) clean; fi
	rm -rf app/build build

# Stop early with a clear message instead of a Gradle stack trace.
check-env:
	@if [ -z "$(JDK)" ]; then \
	  echo "No JDK 17+ found. Install Android Studio (it bundles one) or set JDK=/path/to/jdk."; exit 1; fi
	@v=$$("$(JDK)/bin/java" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1); \
	  if [ -n "$$v" ] && [ "$$v" -lt 17 ]; then \
	    echo "JDK at $(JDK) is version $$v; the Android build needs 17+. Set JDK=..."; exit 1; fi
	@if [ -z "$(ANDROID_SDK)" ]; then \
	  echo "No Android SDK found. Install Android Studio (SDK Manager), or set ANDROID_SDK=..."; exit 1; fi

# ./gradlew (+ gradle/wrapper/gradle-wrapper.jar) isn't in the repository until the first
# build makes it, in an empty scratch folder (so any Gradle version can do it), keeping
# gradle/wrapper/gradle-wrapper.properties as committed: with an installed `gradle` if there is one, otherwise with a copy of
# Gradle downloaded once into .gradle-bootstrap/. Commit gradlew, gradlew.bat and the
# jar afterwards so this step isn't needed again.
GRADLE_BOOT_DIR := .gradle-bootstrap
GRADLE_BOOT := $(CURDIR)/$(GRADLE_BOOT_DIR)/gradle-$(GRADLE_VERSION)/bin/gradle

$(GRADLEW):
	@$(MAKE) --no-print-directory wrapper

wrapper: check-env
	@set -e; \
	if command -v gradle >/dev/null 2>&1; then G=gradle; else \
	  if [ ! -x "$(GRADLE_BOOT)" ]; then \
	    echo "Downloading Gradle $(GRADLE_VERSION) to make the wrapper (once)..."; \
	    mkdir -p $(GRADLE_BOOT_DIR); \
	    curl -fL -o $(GRADLE_BOOT_DIR)/gradle.zip \
	      https://services.gradle.org/distributions/gradle-$(GRADLE_VERSION)-bin.zip; \
	    unzip -q -o $(GRADLE_BOOT_DIR)/gradle.zip -d $(GRADLE_BOOT_DIR); \
	    rm -f $(GRADLE_BOOT_DIR)/gradle.zip; \
	  fi; \
	  G=$(GRADLE_BOOT); \
	fi; \
	tmp=$$(mktemp -d); \
	( cd "$$tmp" && touch settings.gradle && \
	  "$$G" --console=plain -q wrapper --gradle-version $(GRADLE_VERSION) --distribution-type bin ); \
	mkdir -p gradle/wrapper; \
	cp "$$tmp/gradlew" "$$tmp/gradlew.bat" .; \
	cp "$$tmp/gradle/wrapper/gradle-wrapper.jar" gradle/wrapper/; \
	rm -rf "$$tmp"; \
	chmod +x gradlew; \
	echo "Made ./gradlew - commit gradlew, gradlew.bat and gradle/wrapper/gradle-wrapper.jar."

licenses:
	@if [ -z "$(SDKMANAGER)" ]; then \
	  echo "sdkmanager not found: in Android Studio, Settings > Languages & Frameworks >"; \
	  echo "Android SDK > SDK Tools, tick 'Android SDK Command-line Tools (latest)'."; exit 1; fi
	yes | "$(SDKMANAGER)" --licenses

doctor:
	@echo "JDK:          $(if $(JDK),$(JDK),(not found))"
	@if [ -n "$(JDK)" ]; then "$(JDK)/bin/java" -version 2>&1 | head -1 | sed 's/^/              /'; fi
	@echo "Android SDK:  $(if $(ANDROID_SDK),$(ANDROID_SDK),(not found))"
	@echo "sdkmanager:   $(if $(SDKMANAGER),$(SDKMANAGER),(not found - only needed for 'make licenses'))"
	@echo "adb:          $(ADB)"
	@if [ -x $(GRADLEW) ]; then echo "Gradle:       ./gradlew"; \
	  elif command -v gradle >/dev/null 2>&1; then echo "Gradle:       no ./gradlew yet; will make it with $$(command -v gradle)"; \
	  else echo "Gradle:       no ./gradlew yet; the first build downloads Gradle $(GRADLE_VERSION) to make it"; fi

help:
	@sed -n '/^# Usage:/,/^# *make help/p' $(MAKEFILE_LIST) | sed 's/^# \{0,1\}//'
