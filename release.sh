#!/usr/bin/env bash
# Публикация обновления RUUNIT+ в отдельном канале.
set -euo pipefail

VERSION="${1:-}"
NOTES="${2:-Обновление RUUNIT+}"
PACKAGE="ru.uust.schedule.next"
SIGNER="ebe1528ba1b2edce279f51a00730ac473131106374ec70e6fcc0c4a817345ad6"
GRADLE_FILE="app/build.gradle.kts"

if [[ ! "$VERSION" =~ ^[0-9]+(\.[0-9]+)+$ ]]; then
    echo 'Использование: bash release.sh 1.29 "Что изменилось"' >&2
    exit 1
fi
if [[ ! -f keystore.properties ]]; then
    echo 'Нужен комплект подписи RUUNIT+.' >&2
    exit 1
fi
if [[ "$(git branch --show-current)" != "schedule-next" ]]; then
    echo 'Выпускайте обновление из ветки schedule-next.' >&2
    exit 1
fi

CURRENT_VERSION=$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' "$GRADLE_FILE")
CURRENT_CODE=$(sed -n 's/.*versionCode = \([0-9]*\).*/\1/p' "$GRADLE_FILE")
python3 - "$CURRENT_VERSION" "$VERSION" <<'PY'
import sys
current, target = (tuple(int(part) for part in name.split(".")) for name in sys.argv[1:])
width = max(len(current), len(target))
if target + (0,) * (width - len(target)) <= current + (0,) * (width - len(current)):
    raise SystemExit("Номер новой версии должен быть больше текущего.")
PY
NEXT_CODE=$((CURRENT_CODE + 1))
sed -i "s|versionCode = $CURRENT_CODE|versionCode = $NEXT_CODE|" "$GRADLE_FILE"
sed -i "s|versionName = \"[^\"]*\"|versionName = \"$VERSION\"|" "$GRADLE_FILE"

bash ./gradlew :app:testDebugUnitTest :app:assembleRelease --quiet

APK="app/build/outputs/apk/release/app-release.apk"
# Можно задать APK_SIGNER_JAR явно, если Android SDK расположен нестандартно.
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK_DIR" && -f local.properties ]]; then
    SDK_DIR=$(sed -n 's/^sdk.dir=//p' local.properties | sed 's/\\:/:/g;s/\\\\/\\/g')
fi
SIGNER_JAR="${APK_SIGNER_JAR:-}"
if [[ -z "$SIGNER_JAR" && -n "$SDK_DIR" ]]; then
    for candidate in "$SDK_DIR"/build-tools/*/lib/apksigner.jar; do
        [[ ! -f "$candidate" ]] || SIGNER_JAR="$candidate"
    done
fi
if [[ -z "$SIGNER_JAR" ]]; then
    echo 'Укажите APK_SIGNER_JAR — путь к apksigner.jar в Android SDK.' >&2
    exit 1
fi
ACTUAL_SIGNER=$(java -jar "$SIGNER_JAR" verify --print-certs "$APK" |
    sed -n 's/^Signer #1 certificate SHA-256 digest: //p')
if [[ "$ACTUAL_SIGNER" != "$SIGNER" ]]; then
    echo 'Подпись APK отличается от подписи уже выпущенного RUUNIT+.' >&2
    exit 1
fi

mkdir -p updates
OUT="updates/RaspisanieSF-Next-$VERSION.apk"
cp "$APK" "$OUT"
python3 - "$OUT" "$PACKAGE" "$VERSION" "$NEXT_CODE" "$NOTES" <<'PY'
import hashlib
import json
import sys
from pathlib import Path
apk, package, version, code, notes = sys.argv[1:]
data = Path(apk).read_bytes()
manifest = {
    "packageName": package,
    "version": version,
    "versionCode": int(code),
    "apkSize": len(data),
    "apkSha256": hashlib.sha256(data).hexdigest(),
    "notes": notes,
}
Path("updates/manifest.json").write_text(
    json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8",
)
PY

git add "$GRADLE_FILE" updates/manifest.json
git add -f "$OUT"
git commit --only "$GRADLE_FILE" updates/manifest.json "$OUT" -m "RUUNIT+ $VERSION"
git push origin HEAD:refs/heads/schedule-next
