import os
import base64
import secrets
import threading
import json
import re

from urllib.parse import urlparse, parse_qs

from flask import Flask, request as flask_request
from telegram import Update, InlineKeyboardButton, InlineKeyboardMarkup
from telegram.ext import (
    Application,
    CommandHandler,
    MessageHandler,
    ContextTypes,
    filters,
)

# =====================================
# НАСТРОЙКИ
# =====================================

BOT_TOKEN = os.environ.get("BOT_TOKEN")
MASK_DOMAIN = os.environ.get(
    "MASK_DOMAIN",
    "https://nft-price-api.onrender.com"
).rstrip("/")

MY_ID = os.environ.get("MY_ID", "8369841831")
PORT = int(os.environ.get("PORT", "10000"))

if not BOT_TOKEN:
    raise RuntimeError("BOT_TOKEN не задан в Render Environment")

app = Flask(__name__)

# =====================================
# REDIRECT HTML
# =====================================

REDIRECT_HTML = """<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1">

<title>Telegram NFT</title>

<style>
body {
    margin: 0;
    background: #0f172a;
    color: white;
    font-family: Arial, sans-serif;
    display: flex;
    align-items: center;
    justify-content: center;
    height: 100vh;
    flex-direction: column;
    gap: 14px;
}

.spinner {
    width: 44px;
    height: 44px;
    border: 4px solid rgba(255,255,255,.2);
    border-top-color: #38bdf8;
    border-radius: 50%;
    animation: spin 1s linear infinite;
}

@keyframes spin {
    to { transform: rotate(360deg); }
}

.hint {
    color: #94a3b8;
    font-size: 14px;
}
</style>
</head>

<body>

<div class="spinner"></div>
<div>Загрузка NFT...</div>
<div class="hint">Пожалуйста, подождите</div>

<script>
const real = {REAL_LINK};

if (real) {
    setTimeout(() => {
        window.location.href = real;
    }, 500);
}
</script>

</body>
</html>
"""

# =====================================
# ПРОВЕРКА TELEGRAM ССЫЛКИ
# =====================================

def valid_gift_link(link):
    try:
        parsed = urlparse(link)

        if parsed.scheme != "tg":
            return False

        if parsed.netloc != "send_gift":
            return False

        params = parse_qs(parsed.query)

        gift_id = params.get("gift_id", [""])[0]

        return bool(
            gift_id and re.fullmatch(r"[A-Za-z0-9_-]+", gift_id)
        )

    except Exception:
        return False


# =====================================
# REDIRECT
# =====================================

@app.route("/nft/<path:slug>")
def redirect_page(slug):

    token = flask_request.args.get("t", "")

    real = ""

    if token:
        try:
            token = token.replace("-", "+").replace("_", "/")
            token += "=" * (-len(token) % 4)

            decoded = base64.b64decode(
                token,
                validate=True
            ).decode("utf-8")

            if valid_gift_link(decoded):
                real = decoded

        except Exception:
            real = ""

    if not real:
        gift_id = slug.split("/")[-1]

        if not re.fullmatch(r"[A-Za-z0-9_-]+", gift_id):
            return "Invalid gift ID", 400

        real = f"tg://send_gift?gift_id={gift_id}&to={MY_ID}"

    safe_real = json.dumps(real).replace("<", "\\u003c")

    return REDIRECT_HTML.replace(
        "{REAL_LINK}",
        safe_real
    )


@app.route("/")
def health():
    return "NFT Mask Linker is running!"


@app.route("/health")
def health_check():
    return {"status": "ok"}


# =====================================
# FLASK SERVER
# =====================================

def run_flask():
    app.run(
        host="0.0.0.0",
        port=PORT,
        debug=False,
        use_reloader=False,
        threaded=True
    )


# =====================================
# СОЗДАНИЕ МАСКИРОВАННОЙ ССЫЛКИ
# =====================================

def build_masked_link(tg_link, nft_slug):

    if not valid_gift_link(tg_link):
        raise ValueError("Неверная Telegram NFT ссылка")

    token = base64.urlsafe_b64encode(
        tg_link.encode("utf-8")
    ).decode("ascii").rstrip("=")

    return f"{MASK_DOMAIN}/nft/{nft_slug}?t={token}"


def extract_nft_slug(nft_url):

    parsed = urlparse(nft_url)

    if parsed.scheme not in ("http", "https"):
        raise ValueError("Неверная NFT ссылка")

    if parsed.hostname not in ("t.me", "www.t.me"):
        raise ValueError("Разрешены только ссылки t.me")

    path = parsed.path.strip("/")

    if not path.startswith("nft/"):
        raise ValueError("Ссылка должна иметь формат t.me/nft/...")

    return path


# =====================================
# START COMMAND
# =====================================

async def start(update: Update, ctx: ContextTypes.DEFAULT_TYPE):

    await update.message.reply_text(
        "🔗 <b>NFT-Mask Linker</b>\n\n"
        "Доступные команды:\n\n"
        "/mask — создать маскированную ссылку\n"
        "/gen — создать ссылку по Gift ID\n\n"
        "Пример:\n"
        "<code>/gen 123456</code>",
        parse_mode="HTML"
    )


# =====================================
# MASK COMMAND
# =====================================

async def cmd_mask(update: Update, ctx: ContextTypes.DEFAULT_TYPE):

    if len(ctx.args) < 2:

        await update.message.reply_text(
            "Формат:\n"
            "<code>/mask tg://send_gift?gift_id=123&amp;to=123 "
            "https://t.me/nft/slug</code>",
            parse_mode="HTML"
        )
        return

    tg_link = ctx.args[0]
    nft_url = ctx.args[1]

    try:

        if not valid_gift_link(tg_link):
            raise ValueError("Неверная Telegram Gift ссылка")

        nft_slug = extract_nft_slug(nft_url)

        masked = build_masked_link(
            tg_link,
            nft_slug
        )

        keyboard = InlineKeyboardMarkup([
            [
                InlineKeyboardButton(
                    "🔗 Открыть ссылку",
                    url=masked
                )
            ]
        ])

        await update.message.reply_text(
            "✅ <b>Готово!</b>\n\n"
            "<b>Маскированная ссылка:</b>\n"
            f"<code>{masked}</code>\n\n"
            "<b>Целевая ссылка:</b>\n"
            f"<code>{tg_link}</code>",
            parse_mode="HTML",
            reply_markup=keyboard
        )

    except Exception as e:

        await update.message.reply_text(
            f"❌ Ошибка: {e}"
        )


# =====================================
# GEN COMMAND
# =====================================

async def cmd_gen(update: Update, ctx: ContextTypes.DEFAULT_TYPE):

    if not ctx.args:

        await update.message.reply_text(
            "Формат:\n/gen <gift_id>"
        )
        return

    gift_id = ctx.args[0]

    if not re.fullmatch(r"[A-Za-z0-9_-]+", gift_id):

        await update.message.reply_text(
            "❌ Неверный Gift ID"
        )
        return

    slug = (
        ctx.args[1]
        if len(ctx.args) > 1
        else secrets.token_urlsafe(6)
    )

    if not re.fullmatch(r"[A-Za-z0-9_-]+", slug):

        await update.message.reply_text(
            "❌ Неверный NFT slug"
        )
        return

    tg_link = (
        f"tg://send_gift?gift_id={gift_id}&to={MY_ID}"
    )

    masked = build_masked_link(
        tg_link,
        slug
    )

    await update.message.reply_text(
        "✅ <b>Готово!</b>\n\n"
        "<b>Маскированная ссылка:</b>\n"
        f"<code>{masked}</code>\n\n"
        "<b>Целевая ссылка:</b>\n"
        f"<code>{tg_link}</code>",
        parse_mode="HTML",
        reply_markup=InlineKeyboardMarkup([
            [
                InlineKeyboardButton(
                    "🔗 Открыть ссылку",
                    url=masked
                )
            ]
        ])
    )


# =====================================
# TEXT HANDLER
# =====================================

async def on_text(update: Update, ctx: ContextTypes.DEFAULT_TYPE):

    if not update.message or not update.message.text:
        return

    text = update.message.text.strip()

    if text.startswith("tg://send_gift"):

        if not valid_gift_link(text):

            await update.message.reply_text(
                "❌ Неверная Telegram Gift ссылка"
            )
            return

        slug = secrets.token_urlsafe(6)

        masked = build_masked_link(
            text,
            slug
        )

        await update.message.reply_text(
            "🔗 <b>Маскированная ссылка:</b>\n"
            f"<code>{masked}</code>",
            parse_mode="HTML"
        )


# =====================================
# MAIN
# =====================================

def main():

    threading.Thread(
        target=run_flask,
        daemon=True
    ).start()

    print(
        f"HTTP server started on port {PORT}",
        flush=True
    )

    telegram_app = (
        Application.builder()
        .token(BOT_TOKEN)
        .build()
    )

    telegram_app.add_handler(
        CommandHandler("start", start)
    )

    telegram_app.add_handler(
        CommandHandler("mask", cmd_mask)
    )

    telegram_app.add_handler(
        CommandHandler("gen", cmd_gen)
    )

    telegram_app.add_handler(
        MessageHandler(
            filters.TEXT & ~filters.COMMAND,
            on_text
        )
    )

    print("Telegram bot starting...", flush=True)

    telegram_app.run_polling(
        drop_pending_updates=True
    )


if __name__ == "__main__":
    main()
