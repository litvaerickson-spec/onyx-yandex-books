#!/usr/bin/env bash
# Полуавтоматическое развертывание tools/cloud_relay в Yandex Cloud Functions.
# Скрипт не сохраняет пароли на диск и не выводит их в консоль или логи.

set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
INDEX_FILE="$SCRIPT_DIR/index.py"
REQ_FILE="$SCRIPT_DIR/requirements.txt"
VERSION_JSON="$PROJECT_ROOT/version.json"
BUG_CLIENT_JAVA="$PROJECT_ROOT/app/src/main/java/com/onyx/yandexbooks/core/diag/BugReportClient.java"

FUNC_NAME="ybooks-bug-relay"
DRY_RUN=0
SKIP_SMTP_CHECK=0
TMP_DIR=""
YC_BIN=""

SMTP_USER=""
TARGET_EMAIL=""
SMTP_APP_PASSWORD=""
RATE_SALT=""
INVOKE_URL=""

cleanup() {
    if [[ -n "$TMP_DIR" && -d "$TMP_DIR" ]]; then
        rm -rf "$TMP_DIR"
    fi
}
trap cleanup EXIT

on_err() {
    local exit_code="$1"
    local line_no="$2"
    printf '\n[Ошибка] Скрипт остановился на строке %s (код %s).\n' "$line_no" "$exit_code" >&2
}
trap 'on_err "$?" "$LINENO"' ERR

print_usage() {
    cat <<'EOF'
Использование: bash tools/cloud_relay/deploy_yc.sh [параметры]

Параметры:
  --function-name NAME   Имя функции в Yandex Cloud (по умолчанию: ybooks-bug-relay)
  --skip-smtp-check      Пропустить проверку логина/пароля на smtp.yandex.ru перед загрузкой
  --dry-run              Показать шаги без реального деплоя и изменения файлов
  -h, --help             Показать эту справку
EOF
}

log_step() {
    printf '\n==> %s\n' "$1"
}

log_info() {
    printf '    %s\n' "$1"
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --function-name)
            [[ $# -ge 2 ]] || { printf '[Ошибка] Укажите имя после --function-name.\n' >&2; exit 2; }
            FUNC_NAME="$2"
            shift 2
            ;;
        --skip-smtp-check)
            SKIP_SMTP_CHECK=1
            shift
            ;;
        --dry-run)
            DRY_RUN=1
            shift
            ;;
        -h|--help)
            print_usage
            exit 0
            ;;
        *)
            printf '[Ошибка] Неизвестный параметр: %s\n' "$1" >&2
            print_usage >&2
            exit 2
            ;;
    esac
done

require_files() {
    local missing=0
    for f in "$INDEX_FILE" "$REQ_FILE"; do
        if [[ ! -f "$f" ]]; then
            printf '[Ошибка] Не найден обязательный файл: %s\n' "$f" >&2
            missing=1
        fi
    done
    if [[ "$missing" -ne 0 ]]; then
        exit 1
    fi
}

check_dependencies() {
    if ! command -v python3 >/dev/null 2>&1; then
        printf '[Ошибка] Требуется python3, но он не найден в PATH.\n' >&2
        exit 1
    fi
    if ! command -v curl >/dev/null 2>&1; then
        printf '[Ошибка] Требуется curl, но он не найден в PATH.\n' >&2
        exit 1
    fi
}

resolve_yc_bin() {
    if command -v yc >/dev/null 2>&1; then
        YC_BIN="$(command -v yc)"
        return 0
    fi
    if [[ -x "$HOME/yandex-cloud/bin/yc" ]]; then
        YC_BIN="$HOME/yandex-cloud/bin/yc"
        export PATH="$HOME/yandex-cloud/bin:$PATH"
        return 0
    fi
    return 1
}

ensure_yc_installed() {
    log_step "Шаг 1/6. Проверка инструмента Yandex Cloud CLI (yc)"
    if resolve_yc_bin; then
        log_info "Найден: $YC_BIN"
        return 0
    fi

    if [[ "$DRY_RUN" -eq 1 ]]; then
        log_info "[dry-run] Утилита yc не найдена — при обычном запуске будет предложена ее установка в ~/yandex-cloud."
        YC_BIN="yc"
        return 0
    fi

    printf '\nУтилита Yandex Cloud CLI (yc) пока не установлена на этом компьютере.\n'
    printf 'Она нужна, чтобы автоматически загрузить код в ваше облако без кликов на сайте.\n'
    read -r -p "Установить официальный инструмент yc сейчас в папку ~/yandex-cloud? [Y/n]: " ans
    if [[ "${ans:-Y}" =~ ^[NnНн]$ ]]; then
        printf 'Установка отменена. Вы можете поставить yc вручную:\n'
        printf '  curl -sSL https://storage.yandexcloud.net/yandexcloud-yc/install.sh | bash\n'
        exit 1
    fi

    curl -sSL https://storage.yandexcloud.net/yandexcloud-yc/install.sh | bash -s -- -n
    if ! resolve_yc_bin; then
        printf '[Ошибка] Установка завершилась, но yc не найден в ~/yandex-cloud/bin/yc.\n' >&2
        exit 1
    fi
    log_info "Успешно установлено: $YC_BIN"
}

ensure_yc_authorized() {
    log_step "Шаг 2/6. Проверка входа в ваш Yandex Cloud"
    if [[ "$DRY_RUN" -eq 1 ]]; then
        log_info "[dry-run] Проверка активного каталога (folder-id) и прав на Cloud Functions."
        return 0
    fi

    local folder_id=""
    folder_id="$("$YC_BIN" config get folder-id 2>/dev/null || true)"
    if [[ -n "$folder_id" ]] && "$YC_BIN" serverless function list --format json >/dev/null 2>&1; then
        log_info "Доступ к Yandex Cloud активен (каталог folder-id: $folder_id)."
        return 0
    fi

    printf '\nСейчас нужно один раз привязать терминал к вашему аккаунту Yandex Cloud.\n'
    printf 'Что попросит мастер входа (yc init):\n'
    printf '  1. Выберите действие в профиле (обычно 1 — Re-initialize или Create profile default).\n'
    printf '  2. Перейдите по ссылке из терминала в браузере под вашим аккаунтом Yandex Cloud.\n'
    printf '  3. Нажмите «Разрешить», скопируйте одноразовый код и вставьте его обратно сюда.\n'
    printf '  4. Выберите ваше облако и рабочий каталог (обычно цифра 1 / default).\n\n'
    read -r -p "Нажмите Enter, чтобы запустить вход в Yandex Cloud..." _

    "$YC_BIN" init

    folder_id="$("$YC_BIN" config get folder-id 2>/dev/null || true)"
    if [[ -z "$folder_id" ]]; then
        printf '[Ошибка] Не выбран рабочий каталог (folder-id пуст).\n' >&2
        printf 'Повторите запуск скрипта или выполните "yc init" с выбором каталога.\n' >&2
        exit 1
    fi
    if ! "$YC_BIN" serverless function list --format json >/dev/null 2>&1; then
        printf '[Ошибка] Не удалось открыть список Cloud Functions в каталоге %s.\n' "$folder_id" >&2
        printf 'Убедитесь в консоли Yandex Cloud, что платежный аккаунт привязан к этому облаку.\n' >&2
        exit 1
    fi
    log_info "Подключение настроено (каталог folder-id: $folder_id)."
}

trim_ws() {
    local s="$1"
    s="${s#"${s%%[![:space:]]*}"}"
    s="${s%"${s##*[![:space:]]}"}"
    printf '%s' "$s"
}

is_valid_email() {
    local val="$1"
    [[ "$val" =~ ^[^[:space:]@]+@[^[:space:]@]+\.[^[:space:]@]+$ ]]
}

test_smtp_login() {
    local smtp_user="$1"
    local smtp_pass="$2"
    SMTP_TEST_USER="$smtp_user" SMTP_TEST_PASS="$smtp_pass" python3 - <<'PY'
import os
import smtplib
import sys

user = os.environ["SMTP_TEST_USER"]
password = os.environ["SMTP_TEST_PASS"]
try:
    with smtplib.SMTP_SSL("smtp.yandex.ru", 465, timeout=12) as server:
        server.login(user, password)
    sys.exit(0)
except smtplib.SMTPAuthenticationError as exc:
    print(f"AUTH_ERR:{exc}", file=sys.stderr)
    sys.exit(2)
except Exception as exc:
    print(f"NET_ERR:{exc}", file=sys.stderr)
    sys.exit(3)
PY
}

prompt_sender_email() {
    while true; do
        printf '\n--- Вопрос 1 из 3: Почта-отправитель ---\n'
        printf 'Укажите вашу ОТДЕЛЬНУЮ почту на Яндексе, от имени которой будут уходить письма.\n'
        printf 'Пример: mybooks.bugs@yandex.ru\n'
        printf 'Введите email-отправитель: '
        read -r SMTP_USER
        SMTP_USER="$(trim_ws "$SMTP_USER")"
        if is_valid_email "$SMTP_USER"; then
            break
        fi
        printf '[Подсказка] Введите полный адрес электронной почты, например: box@yandex.ru\n'
    done
}

prompt_target_email() {
    while true; do
        printf '\n--- Вопрос 2 из 3: Почта-получатель ---\n'
        printf 'Укажите почту, НА КОТОРУЮ должны приходить письма с отчетами об ошибках.\n'
        printf 'Можно указать вашу основную личную почту ИЛИ оставить этот же ящик (%s).\n' "$SMTP_USER"
        printf 'Введите email-получатель [просто нажмите Enter, чтобы слать на %s]: ' "$SMTP_USER"
        read -r TARGET_EMAIL
        TARGET_EMAIL="$(trim_ws "$TARGET_EMAIL")"
        if [[ -z "$TARGET_EMAIL" ]]; then
            TARGET_EMAIL="$SMTP_USER"
            break
        fi
        if is_valid_email "$TARGET_EMAIL"; then
            break
        fi
        printf '[Подсказка] Введите корректный email или оставьте строку пустой.\n'
    done
}

prompt_app_password_with_check() {
    while true; do
        printf '\n--- Вопрос 3 из 3: Пароль приложения Яндекс Почты ---\n'
        printf 'ВАЖНО: сюда нужен НЕ обычный пароль от аккаунта Яндекса, а специальный пароль для почты.\n'
        printf 'Где его взять за 20 секунд:\n'
        printf '  1. Откройте страницу: https://id.yandex.ru/security/app-passwords\n'
        printf '     (войдите под вашей почтой-отправителем: %s)\n' "$SMTP_USER"
        printf '  2. Нажмите «Создать пароль приложения» -> выберите пункт «Почта».\n'
        printf '  3. Задайте любое название (например: YBooks Relay) и нажмите «Создать».\n'
        printf '  4. Скопируйте выданный код (обычно 16 латинских букв).\n'
        printf '  5. Откройте почту https://mail.yandex.ru/#setup/client под ящиком %s,\n' "$SMTP_USER"
        printf '     перейдите в Настройки -> Все настройки -> Почтовые программы\n'
        printf '     и включите «С сервера imap.yandex.ru по протоколу IMAP» и «Пароли приложений и OAuth-токены».\n'
        printf '\nПри вводе пароль на экране не отображается — просто вставьте его и нажмите Enter.\n'
        printf 'Вставьте пароль приложения для %s: ' "$SMTP_USER"
        read -r -s SMTP_APP_PASSWORD
        printf '\n'
        SMTP_APP_PASSWORD="$(printf '%s' "$SMTP_APP_PASSWORD" | tr -d '[:space:]')"

        if [[ ${#SMTP_APP_PASSWORD} -lt 8 ]]; then
            printf '[Подсказка] Пароль слишком короткий (%s симв.). Попробуйте вставить еще раз.\n' "${#SMTP_APP_PASSWORD}"
            continue
        fi

        if [[ "$SKIP_SMTP_CHECK" -eq 1 ]]; then
            log_info "Пароль принят (${#SMTP_APP_PASSWORD} симв.), проверка SMTP пропущена по флагу."
            break
        fi

        printf '    Проверяю вход на smtp.yandex.ru:465...\n'
        local rc=0
        if test_smtp_login "$SMTP_USER" "$SMTP_APP_PASSWORD" 2>"$TMP_DIR/smtp_err.txt"; then
            rc=0
        else
            rc=$?
        fi

        if [[ "$rc" -eq 0 ]]; then
            log_info "Отлично: Яндекс Почта приняла логин и пароль приложения!"
            break
        elif [[ "$rc" -eq 2 ]]; then
            printf '[Ошибка] Яндекс Почта отклонила логин или пароль.\n'
            if [[ -s "$TMP_DIR/smtp_err.txt" ]]; then
                printf '    Ответ сервера: %s\n' "$(head -n 1 "$TMP_DIR/smtp_err.txt")"
            fi
            printf 'Проверьте 3 частые причины:\n'
            printf '  1) В https://mail.yandex.ru/#setup/client (Настройки -> Почтовые программы) для %s\n' "$SMTP_USER"
            printf '     НЕ включена галочка «С сервера imap.yandex.ru по протоколу IMAP» и «Пароли приложений».\n'
            printf '  2) На https://id.yandex.ru/security/app-passwords пароль создан под ДРУГИМ аккаунтом Яндекса.\n'
            printf '  3) Введен обычный пароль от аккаунта вместо пароля приложения для «Почты».\n'
            read -r -p "Хотите поменять и почту-отправитель тоже? [y/N]: " change_email
            if [[ "${change_email:-N}" =~ ^[YyДд]$ ]]; then
                prompt_sender_email
                prompt_target_email
            fi
        else
            printf '[Предупреждение] Не удалось соединиться с smtp.yandex.ru:465 с этого ПК (%s).\n' "$(head -n 1 "$TMP_DIR/smtp_err.txt" 2>/dev/null || true)"
            read -r -p "Продолжить деплой в облако без локальной проверки SMTP? [Y/n]: " cont
            if [[ "${cont:-Y}" =~ ^[NnНн]$ ]]; then
                continue
            fi
            break
        fi
    done
}

collect_mail_settings() {
    log_step "Шаг 3/6. Настройка почты для отправки отчетов"
    cat <<'EOF'
Сейчас нужно ввести 3 параметра для пересылки отчетов на почту.
Все остальное (соль хеширования RATE_SALT, упаковку архива, квоты, публичный доступ
и адрес smtp.yandex.ru:465) скрипт настроит сам автоматически.

Секреты НЕ сохраняются в файлы проекта и НЕ попадают в Git.
EOF

    if [[ "$DRY_RUN" -eq 1 ]]; then
        SMTP_USER="example-sender@yandex.ru"
        TARGET_EMAIL="example-target@yandex.ru"
        SMTP_APP_PASSWORD="dry-run-placeholder"
        log_info "[dry-run] Интерактивный опрос пропущен."
        return 0
    fi

    prompt_sender_email
    prompt_target_email
    prompt_app_password_with_check
}

package_and_deploy() {
    log_step "Шаг 4/6. Упаковка и загрузка функции \"$FUNC_NAME\" в Yandex Cloud"
    RATE_SALT="$(python3 -c 'import secrets; print(secrets.token_hex(16))')"
    local zip_path="$TMP_DIR/cloud_relay.zip"

    SRC_INDEX="$INDEX_FILE" SRC_REQ="$REQ_FILE" OUT_ZIP="$zip_path" python3 - <<'PY'
import os
import zipfile

with zipfile.ZipFile(os.environ["OUT_ZIP"], "w", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write(os.environ["SRC_INDEX"], arcname="index.py")
    zf.write(os.environ["SRC_REQ"], arcname="requirements.txt")
PY
    log_info "Архив собран (index.py + requirements.txt)."

    if [[ "$DRY_RUN" -eq 1 ]]; then
        log_info "[dry-run] Будет создана/обновлена функция $FUNC_NAME (runtime python312, 128m, timeout 15s, concurrency 2)."
        log_info "[dry-run] Будет включен публичный доступ: yc serverless function allow-unauthenticated-invoke $FUNC_NAME"
        INVOKE_URL="https://functions.yandexcloud.net/dry-run-function-id"
        return 0
    fi

    if ! "$YC_BIN" serverless function get "$FUNC_NAME" >/dev/null 2>&1; then
        log_info "Создаю новую функцию $FUNC_NAME..."
        "$YC_BIN" serverless function create \
            --name "$FUNC_NAME" \
            --description "Anonymous bug and crash report relay for Yandex Books Lite" >/dev/null
    else
        log_info "Функция $FUNC_NAME уже существует, загружаю новую версию..."
    fi

    "$YC_BIN" serverless function version create \
        --function-name "$FUNC_NAME" \
        --runtime python312 \
        --entrypoint index.handler \
        --memory 128m \
        --execution-timeout 15s \
        --concurrency 2 \
        --source-path "$zip_path" \
        --environment "SMTP_HOST=smtp.yandex.ru" \
        --environment "SMTP_PORT=465" \
        --environment "SMTP_USER=$SMTP_USER" \
        --environment "SMTP_APP_PASSWORD=$SMTP_APP_PASSWORD" \
        --environment "TARGET_EMAIL=$TARGET_EMAIL" \
        --environment "RATE_SALT=$RATE_SALT" >/dev/null

    log_info "Открываю публичный HTTPS-доступ для приложения (без токенов)..."
    "$YC_BIN" serverless function allow-unauthenticated-invoke "$FUNC_NAME" >/dev/null

    INVOKE_URL="$("$YC_BIN" serverless function get "$FUNC_NAME" --format json | python3 -c 'import json, sys; print((json.load(sys.stdin) or {}).get("http_invoke_url", "").strip())')"
    if [[ -z "$INVOKE_URL" ]]; then
        printf '[Ошибка] Не удалось получить http_invoke_url для функции %s.\n' "$FUNC_NAME" >&2
        exit 1
    fi
    log_info "Готово! Адрес функции: $INVOKE_URL"
}

verify_cloud_endpoint() {
    log_step "Шаг 5/6. Проверка отклика функции в облаке"
    if [[ "$DRY_RUN" -eq 1 ]]; then
        log_info "[dry-run] GET-пинг и опциональный тестовый отчет пропущены."
        return 0
    fi

    local http_code=""
    http_code="$(curl -sS -o "$TMP_DIR/get_resp.txt" -w "%{http_code}" "$INVOKE_URL" || true)"
    if [[ "$http_code" == "405" ]]; then
        log_info "Функция отвечает корректно (GET -> HTTP 405 Method Not Allowed от index.py)."
    else
        printf '[Предупреждение] Неожиданный ответ GET %s (код %s): %s\n' \
            "$INVOKE_URL" "$http_code" "$(cat "$TMP_DIR/get_resp.txt" 2>/dev/null || true)"
    fi

    printf '\nХотите сразу отправить 1 пробный отчет, чтобы убедиться, что письмо придет на %s?\n' "$TARGET_EMAIL"
    read -r -p "Отправить тестовый отчет сейчас? [y/N]: " send_test
    if [[ "${send_test:-N}" =~ ^[YyДд]$ ]]; then
        local test_code=""
        local test_body=""
        test_body="$(python3 - <<'PY'
import json
import secrets

rid = "#RPT-" + secrets.token_hex(3).upper()
payload = {
    "reportId": rid,
    "category": "Кнопки / другое",
    "comment": "Тестовая проверка доставки из deploy_yc.sh",
    "appVersion": "2.0.8 (71)",
    "device": "Yandex Cloud Deploy Check",
    "android": "Linux-CLI",
    "diagLog": f"Diag Report ID: {rid}\nApp: 2.0.8 (71)\nNote: smoke check from deploy_yc.sh\n",
}
print(json.dumps(payload, ensure_ascii=False))
PY
)"
        test_code="$(curl -sS -X POST "$INVOKE_URL" \
            -H "Content-Type: application/json; charset=utf-8" \
            --data "$test_body" \
            -o "$TMP_DIR/post_resp.txt" -w "%{http_code}" || true)"
        if [[ "$test_code" == "200" ]]; then
            log_info "Тестовый отчет принят сервером (HTTP 200): $(cat "$TMP_DIR/post_resp.txt")"
            log_info "Проверьте входящие (и папку «Спам» на всякий случай) в ящике: $TARGET_EMAIL"
        else
            printf '[Ошибка] Тестовая отправка вернула HTTP %s: %s\n' \
                "$test_code" "$(cat "$TMP_DIR/post_resp.txt" 2>/dev/null || true)" >&2
        fi
    fi
}

patch_project_url() {
    log_step "Шаг 6/6. Подключение адреса функции к проекту"
    if [[ "$DRY_RUN" -eq 1 ]]; then
        log_info "[dry-run] Предложит записать URL в version.json и BugReportClient.java."
        return 0
    fi

    printf '\n========================================================================\n'
    printf 'Публичный URL вашего релея готов (это НЕ секрет, его можно передавать):\n\n'
    printf '  %s\n\n' "$INVOKE_URL"
    printf '========================================================================\n'

    read -r -p "Записать этот URL сразу в version.json и BugReportClient.java? [Y/n]: " do_patch
    if [[ "${do_patch:-Y}" =~ ^[NnНн]$ ]]; then
        printf '\nХорошо, файлы проекта не изменялись.\n'
        printf 'Просто скопируйте ссылку выше в чат — агент обновит файлы, пересоберет APK и прогонит тесты.\n'
        return 0
    fi

    RELAY_URL="$INVOKE_URL" VERSION_PATH="$VERSION_JSON" CLIENT_PATH="$BUG_CLIENT_JAVA" python3 - <<'PY'
import json
import os
import re
from pathlib import Path

relay_url = os.environ["RELAY_URL"].strip()

version_path = Path(os.environ["VERSION_PATH"])
data = json.loads(version_path.read_text(encoding="utf-8"))
data["reportUrl"] = relay_url
version_path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

client_path = Path(os.environ["CLIENT_PATH"])
src = client_path.read_text(encoding="utf-8")
pattern = r'(public static final String DEFAULT_REPORT_URL = )"[^"]*";'
matches = re.findall(pattern, src)
if len(matches) != 1:
    raise RuntimeError(f"Expected 1 DEFAULT_REPORT_URL match, found {len(matches)}")
updated = re.sub(pattern, lambda m: m.group(1) + f'"{relay_url}";', src, count=1)
client_path.write_text(updated, encoding="utf-8")
PY
    log_info "URL записан в version.json и BugReportClient.java."
    printf '\nГотово! Напишите агенту в чат «я задеплоил релей» (или пришлите ссылку %s),\n' "$INVOKE_URL"
    printf 'чтобы он пересобрал APK, проверил отправку с эмулятора и сделал локальный коммит.\n'
}

main() {
    require_files
    check_dependencies
    TMP_DIR="$(mktemp -d)"

    ensure_yc_installed
    ensure_yc_authorized
    collect_mail_settings
    package_and_deploy
    verify_cloud_endpoint
    patch_project_url
}

main "$@"
