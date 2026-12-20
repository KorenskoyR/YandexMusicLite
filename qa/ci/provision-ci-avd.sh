#!/usr/bin/env bash
# No adb or host customization outside a disposable GitHub runner.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_ENVIRONMENT:-}" == github-hosted ]]
sdkmanager 'platforms;android-37.0' 'build-tools;37.0.0' 'emulator' 'platform-tools' 'system-images;android-35;google_apis;x86_64'
test -c /dev/kvm
sudo setfacl -m "u:$(id -un):rw" /dev/kvm
echo no | avdmanager create avd --name qa_api35 --package 'system-images;android-35;google_apis;x86_64' --force
