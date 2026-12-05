# Entercom: local build, install and release helpers.  `make help` lists them.
#
# These mirror what CI runs (.github/workflows/ci.yml) and what we do by hand
# to put builds on our own devices. Apple signing uses a free personal team,
# so iOS reaches a phone only through Xcode / devicectl from this machine.

SHELL := /bin/bash
.SHELLFLAGS := -eu -o pipefail -c
.DEFAULT_GOAL := help

# --- Apple -------------------------------------------------------------------
DEVELOPER_DIR ?= /Applications/Xcode.app/Contents/Developer
export DEVELOPER_DIR
TEAM    ?= GY9DN5AY64
CONFIG  ?= Debug
DERIVED ?= Entercom/build
BUNDLE_ID := com.beprajwal.entercom

# Our phones, by nickname: make install-ios DEVICE=14pm
IPHONE_14PM := 00008120-001824A63AF3C01E
IPHONE_13   := 00008110-0012082C1412801E
DEVICE ?=
override DEVICE_ID = $(or $(if $(filter 14pm,$(DEVICE)),$(IPHONE_14PM)),$(if $(filter 13,$(DEVICE)),$(IPHONE_13)),$(DEVICE))

MAC_INSTALL_DIR ?= /Applications

# --- Android -----------------------------------------------------------------
# Select one application module; the catalog and spike remain installable:
#   make install-android ANDROID_MODULE=catalog ANDROID_APP_ID=com.beprajwal.entercom.catalog
#   make install-android ANDROID_DIR=spikes/BLEProbeAndroid ANDROID_MODULE=app ANDROID_APP_ID=com.beprajwal.bleprobe
ANDROID_DIR     ?= Android
ANDROID_MODULE  ?= app
ANDROID_APP_ID  ?= com.beprajwal.entercom
ANDROID_VARIANT ?= debug
# The app runs `check` (unit tests, lint, the android.* import guard); the spike has no such gate.
ANDROID_TASKS   ?= $(if $(filter Android,$(ANDROID_DIR)),check assembleDebug,assembleDebug testDebugUnitTest)
JAVA_HOME       ?= /opt/homebrew/opt/openjdk@17
ANDROID_HOME    ?= /opt/homebrew/share/android-commandlinetools
export JAVA_HOME ANDROID_HOME
# Wireless adb: ADB_CONNECT=192.168.1.20:5555 connects first; SERIAL picks one of several devices.
ADB_CONNECT ?=
SERIAL      ?=
ADB := adb $(if $(SERIAL),-s "$(SERIAL)",$(if $(ADB_CONNECT),-s "$(ADB_CONNECT)"))
# Release signing for ANDROID_VARIANT=release, never in the repo.
RELEASE_ENV ?= $(HOME)/.entercom-release/entercom-release.env

.PHONY: help test generate build-ios build-mac ci-apple install-ios install-mac \
        build-android install-android release

help: ## List the targets
	@grep -hE '^[a-z-]+:.*## ' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "  %-16s %s\n", $$1, $$2}'
	@echo
	@echo "  install-ios DEVICE=14pm|13|<udid>   install-android ANDROID_MODULE=app|catalog ADB_CONNECT=<ip:port>   release VERSION=x.y.z"

test: ## EntercomKit unit tests (swift test)
	cd Entercom/Packages/EntercomKit && swift test

generate: ## Regenerate Entercom.xcodeproj from project.yml
	cd Entercom && xcodegen generate

build-ios: generate ## Unsigned iOS app + widget, generic device (as CI)
	xcodebuild build -project Entercom/Entercom.xcodeproj -scheme Entercom \
	  -destination 'generic/platform=iOS' -configuration $(CONFIG) -derivedDataPath $(DERIVED) \
	  CODE_SIGNING_ALLOWED=NO -quiet

build-mac: generate ## Unsigned Mac app (as CI)
	xcodebuild build -project Entercom/Entercom.xcodeproj -scheme EntercomMac \
	  -destination 'generic/platform=macOS' -configuration $(CONFIG) -derivedDataPath $(DERIVED) \
	  CODE_SIGNING_ALLOWED=NO -quiet

ci-apple: test build-ios build-mac ## Everything the CI apple job runs

install-ios: generate ## Build with the team, install and launch on DEVICE=14pm|13|<udid>
	@[[ -n "$(DEVICE_ID)" ]] || { echo "DEVICE=14pm|13|<udid> is required (xcrun devicectl list devices)"; exit 2; }
	xcodebuild build -project Entercom/Entercom.xcodeproj -scheme Entercom \
	  -destination "platform=iOS,id=$(DEVICE_ID)" -configuration $(CONFIG) -derivedDataPath $(DERIVED) \
	  DEVELOPMENT_TEAM=$(TEAM) -allowProvisioningUpdates -quiet
	xcrun devicectl device install app --device "$(DEVICE_ID)" "$(DERIVED)/Build/Products/$(CONFIG)-iphoneos/Entercom.app"
	xcrun devicectl device process launch --device "$(DEVICE_ID)" --terminate-existing $(BUNDLE_ID)

install-mac: generate ## Build with the team, copy to /Applications and open
	xcodebuild build -project Entercom/Entercom.xcodeproj -scheme EntercomMac \
	  -destination 'platform=macOS' -configuration $(CONFIG) -derivedDataPath $(DERIVED) \
	  DEVELOPMENT_TEAM=$(TEAM) -allowProvisioningUpdates -quiet
	-osascript -e 'quit app "Entercom"' 2>/dev/null
	rm -rf "$(MAC_INSTALL_DIR)/Entercom.app"
	ditto "$(DERIVED)/Build/Products/$(CONFIG)/Entercom.app" "$(MAC_INSTALL_DIR)/Entercom.app"
	open "$(MAC_INSTALL_DIR)/Entercom.app"

build-android: ## Gradle build + checks (ANDROID_DIR, as CI)
	@[[ -x "$(ANDROID_DIR)/gradlew" ]] || { echo "no Gradle project at $(ANDROID_DIR) (set ANDROID_DIR=spikes/BLEProbeAndroid for the spike)"; exit 2; }
	cd $(ANDROID_DIR) && ./gradlew $(ANDROID_TASKS)

install-android: ## adb install + launch (ANDROID_MODULE=app, ANDROID_VARIANT=debug|release, ADB_CONNECT=ip:port)
	@[[ -x "$(ANDROID_DIR)/gradlew" ]] || { echo "no Gradle project at $(ANDROID_DIR) (set ANDROID_DIR=spikes/BLEProbeAndroid ANDROID_MODULE=app ANDROID_APP_ID=com.beprajwal.bleprobe)"; exit 2; }
	$(if $(ADB_CONNECT),adb connect $(ADB_CONNECT))
	@if [[ "$(ANDROID_VARIANT)" == release ]]; then \
	  [[ -r "$(RELEASE_ENV)" ]] || { echo "release signing needs $(RELEASE_ENV)"; exit 2; }; \
	  set -a; source "$(RELEASE_ENV)"; set +a; \
	  cd $(ANDROID_DIR) && ./gradlew --init-script "$(CURDIR)/scripts/android/release.init.gradle" :$(ANDROID_MODULE):assembleRelease; \
	else \
	  cd $(ANDROID_DIR) && ./gradlew :$(ANDROID_MODULE):assembleDebug; \
	fi
	@apk="$$(find '$(ANDROID_DIR)/$(ANDROID_MODULE)/build/outputs/apk/$(ANDROID_VARIANT)' -maxdepth 1 -type f -name '*.apk' | head -1)"; \
	  [[ -n "$$apk" ]] || { echo "no $(ANDROID_MODULE) $(ANDROID_VARIANT) APK found"; exit 1; }; \
	  echo "installing $$apk"; \
	  $(ADB) install -r "$$apk" || { \
	    echo "INSTALL_FAILED_UPDATE_INCOMPATIBLE (signature differs, debug vs release): on the selected device, adb uninstall $(ANDROID_APP_ID), then retry"; \
	    echo "INSTALL_FAILED_VERSION_DOWNGRADE (lower versionCode than installed): on the selected device, adb install -r -d \"$$apk\""; \
	    exit 1; }
	@component="$$( $(ADB) shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $(ANDROID_APP_ID) | tr -d '\r' | tail -n 1 )"; \
	  [[ "$$component" == "$(ANDROID_APP_ID)/"* ]] || { echo "no launcher activity for $(ANDROID_APP_ID)"; exit 1; }; \
	  $(ADB) shell am start -n "$$component"

release: ## Tag vVERSION and push it (runs checks first); CI builds the release
	scripts/release.sh "$(VERSION)"
