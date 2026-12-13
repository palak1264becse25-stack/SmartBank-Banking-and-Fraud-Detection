#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
OUT_DIR="$PROJECT_DIR/out"
MYSQL_JAR="${MYSQL_JAR:-$HOME/.m2/repository/com/mysql/mysql-connector-j/9.5.0/mysql-connector-j-9.5.0.jar}"

if [[ ! -f "$MYSQL_JAR" ]]; then
    echo "[ERROR] MySQL Connector/J JAR not found:"
    echo "$MYSQL_JAR"
    exit 1
fi

mkdir -p "$OUT_DIR"

# Quote every source path so paths containing spaces work with javac.
: > "$OUT_DIR/sources.txt"
while IFS= read -r -d '' source; do
    printf '"%s"\n' "$source" >> "$OUT_DIR/sources.txt"
done < <(find "$PROJECT_DIR/src/main/java" -name "*.java" -print0)

echo "[1/3] Compiling Java sources..."
javac --release 25 -cp "$MYSQL_JAR" -d "$OUT_DIR" @"$OUT_DIR/sources.txt"

echo "[2/3] Copying application resources..."
cp -R "$PROJECT_DIR/src/main/resources/." "$OUT_DIR/"

echo "[3/3] Starting SmartBank..."
cd "$PROJECT_DIR"
exec java -cp "$OUT_DIR:$MYSQL_JAR" SmartBankWebServer "${1:-8080}"
