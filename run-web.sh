#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
OUT_DIR="$PROJECT_DIR/out"
MYSQL_JAR="${MYSQL_JAR:-$HOME/.m2/repository/com/mysql/mysql-connector-j/9.5.0/mysql-connector-j-9.5.0.jar}"

if [[ ! -f "$MYSQL_JAR" ]]; then
  echo "[ERROR] MySQL Connector/J JAR not found at: $MYSQL_JAR"
  echo "Set MYSQL_JAR=/path/to/mysql-connector-j.jar and re-run."
  exit 1
fi

mkdir -p "$OUT_DIR"
find "$PROJECT_DIR/src/main/java" -name "*.java" > "$OUT_DIR/sources.txt"
javac --release 25 -cp "$MYSQL_JAR" -d "$OUT_DIR" @"$OUT_DIR/sources.txt"
cp -R "$PROJECT_DIR/src/main/resources/"* "$OUT_DIR/"

cd "$PROJECT_DIR"
exec java -cp "$OUT_DIR:$MYSQL_JAR" SmartBankWebServer "${1:-8080}"
