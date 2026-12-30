#!/data/data/com.termux/files/usr/bin/bash
#
# build-hma.sh
# Commits the Duck-hardening patch to your Hide-My-Applist fork and lets GitHub
# Actions build the debug APK (no Android SDK needed on your phone).
#
# Run from Termux:   bash build-hma.sh
#
# Requires: git, and the file HMA-duck-hardening.patch sitting in the repo folder
# (the one you already cp'd in). Nothing else is needed locally — the build runs
# on GitHub's runners.

set -euo pipefail

REPO_DIR="${HOME}/Hide-My-Applist"
PATCH_NAME="HMA-duck-hardening.patch"
REPO_SLUG="dayztry06-hub/Hide-My-Applist"
BRANCH="master"
MARKER="xposed/src/main/java/icu/nullptr/hidemyapplist/xposed/hook/PermissionManagerHook.kt"

cd "$REPO_DIR"

echo "==> [1/6] git identity (only set if missing)"
git config user.name  >/dev/null 2>&1 || git config user.name  "dayztry06-hub"
git config user.email >/dev/null 2>&1 || git config user.email "dayztry06-hub@users.noreply.github.com"

echo "==> [2/6] apply patch (skipped if already applied)"
if [ -f "$MARKER" ]; then
  echo "    already applied."
elif [ -f "$PATCH_NAME" ]; then
  git apply "$PATCH_NAME"
  echo "    applied $PATCH_NAME."
else
  echo "!!! $PATCH_NAME not found in $REPO_DIR — put the patch here first." >&2
  exit 1
fi

echo "==> [3/6] disable secret-dependent CI (official signing + Crowdin) on the fork"
for wf in main.yml crowdin.yml; do
  if [ -f ".github/workflows/$wf" ]; then
    git mv ".github/workflows/$wf" ".github/workflows/$wf.disabled"
    echo "    disabled $wf"
  fi
done

echo "==> [4/6] write fork-safe debug build workflow"
mkdir -p .github/workflows
cat > .github/workflows/fork-build.yml <<'YML'
name: Fork Build
on:
  push:
    branches: [ master ]
  workflow_dispatch:
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
        with:
          submodules: recursive
          fetch-depth: 0
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: '21'
      - name: Build debug APK
        run: |
          echo 'org.gradle.jvmargs=-Xmx2048m' >> gradle.properties
          chmod +x gradlew
          ./gradlew prebuild
          ./gradlew :app:assembleDebug
      - uses: actions/upload-artifact@v4
        with:
          name: HMA-debug-apk
          if-no-files-found: error
          path: |
            app/build/outputs/apk/debug/*.apk
            app/build/apk/debug/*.apk
YML

echo "==> [5/6] commit"
git add -A
git commit -m "Harden against Duck: PermissionManagerHook + PackageInstallerSessionHook; fork-safe CI" \
  || echo "    nothing new to commit."

echo "==> [6/6] push (enter your GitHub username + PAT when asked; token is NOT stored)"
read -r -p "GitHub username [dayztry06-hub]: " GH_USER
GH_USER="${GH_USER:-dayztry06-hub}"
read -r -s -p "GitHub token (PAT, hidden): " GH_TOKEN; echo
git push "https://${GH_USER}:${GH_TOKEN}@github.com/${REPO_SLUG}.git" "$BRANCH"
unset GH_TOKEN

echo
echo "Done. Watch the build here:"
echo "  https://github.com/${REPO_SLUG}/actions"
echo "When 'Fork Build' turns green, open that run and download the APK from"
echo "Artifacts -> HMA-debug-apk."
