# bot.py — NFT-Mask Linker + Flask Redirect
# Render / Python 3.13
#
# Required Render Environment variables:
# BOT_TOKEN  = your NEW Telegram bot token from @BotFather
# MY_ID      = recipient Telegram ID
# MASK_DOMAIN = https://your-render-service.onrender.com
#
# Start Command: python bot.py

import os
import re
import json
import base64
import secrets
import asyncio
import threading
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

# ---------------- CONFIG ----------------

BOT_TOKEN = os.environ.get("BOT_TOKEN")
MASK_DOMAIN = os.environ.get(
    "MASK_DOMAIN",
    "https://nft-price-api.onrender.com",
).rstrip("/")
MY_ID = os.environ.get("MY_ID", "8369841831")
PORT = int(os.environ.get("PORT", "10000"))

if not BOT_TOKEN:
    raise RuntimeError(
        "BOT_TOKEN is missing. Set it in Render → Environment."
    )

app = Flask(__name__)

# ---------------- LINK HELPERS ----------------

def valid_gift_link(link: str) -> bool:
    """Accept a Telegram send_gift deep link with a gift_id."""
    try:
        parsed = urlparse(link)
        if parsed.scheme != "tg" or parsed.netloc != "send_gift":
            return False

        gift_id = parse_qs(parsed.query).get("gift_id", [""])[0]
        return bool(gift_id and re.fullmatch(r"[A-Za-z0-9_-]+", gift_id))
    except Exception:
        return False


def normalize_slug(slug: str) -> str:
    """Use one slug segment/path below /nft/, avoiding /nft/nft/..."""
    slug = slug.strip("/")
    if slug.startswith("nft/"):
        slug = slug[4:]
    if not slug or not re.fullmatch(r"[A-Za-z0-9_-]+", slug):
        raise ValueError("Invalid NFT slug. Use letters, numbers, _ or -.")
    return slug


def build_masked_link(tg_link: str, nft_slug: str) -> str:
    if not valid_gift_link(tg_link):
        raise ValueError("Invalid tg://send_gift link.")

    slug = normalize_slug(nft_slug)
    token = base64.urlsafe_b64encode(
        tg_link.encode("utf-8")
    ).decode("ascii").rstrip("=")

    return f"{MASK_DOMAIN}/nft/{slug}?t={token}"


def extract_nft_slug(nft_url: str) -> str:
    parsed = urlparse(nft_url)

    if parsed.scheme not in ("http", "https"):
        raise ValueError("NFT URL must start with https://")

    if parsed.hostname not in ("t.me", "www.t.me"):
        raise ValueError("Only t.me NFT links are accepted.")

    path = parsed.path.strip("/")
    if not path.startswith("nft/"):
        raise ValueError("Expected a link in the form https://t.me/nft/SLUG")

    return normalize_slug(path[len("nft/"):])


# ---------------- FLASK REDIRECT ----------------

REDIRECT_HTML = """<!doctype html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Telegram NFT</title>
<style>
body {
  margin: 0; background: #0f172a; color: #fff;
  font-family: Arial, sans-serif; display: flex;
  align-items: center; justify-content: center;
  height: 100vh; flex-direction: column; gap: 14px;
}
.spinner {
  width: 44px; height: 44px;
  border: 4px solid rgba(255,255,255,.2);
  border-top-color: #38bdf8; border-radius: 50%;
  animation: spin 1s linear infinite;
}
@keyframes spin { to { transform: rotate(360deg); } }
.hint { color: #94a3b8; font-size: 14px; }
</style>
</head>
<body>
<div class="spinner"></div>
<div>Загрузка NFT...</div>
<div class="hint">Пожалуйста, подождите</div>
<script>
const real = {REAL_LINK};
if (real) {
  setTimeout(() => { window.location.href = real; }, 500);
}
</script>
</body>
</html>
"""


@app.route("/")
def health():
    return "NFT Mask Linker is running!"


@app.route("/health")
def health_check():
    return {"status": "ok"}


@app.route("/nft/<path:slug>")
def redirect_page(slug):
    token = flask_request.args.get("t", "")
    real = ""

    if token:
        try:
            padded = token.replace("-", "+").replace("_", "/")
            padded += "=" * (-len(padded) % 4)
            decoded = base64.b64decode(
                padded, validate=True
            ).decode("utf-8")

            if valid_gift_link(decoded):
                real = decoded
        except Exception:
            real = ""

    # If no valid encoded link was supplied, construct the gift link
    # from the final slug segment.
    if not real:
        gift_id = slug.split("/")[-1]
        if not re.fullmatch(r"[A-Za-z0-9_-]+", gift_id):
            return "Invalid gift ID", 400
        real = f"tg://send_gift?gift_id={gift_id}&to={MY_ID}"

    safe_real = json.dumps(real).replace("<", "\\u003c")
    return REDIRECT_HTML.replace("{REAL_LINK}", safe_real)


def run_flask():
    app.run(
        host="0.0.0.0",
        port=PORT,
        debug=False,
        use_reloader=False,
        threaded=True,
    )


# ---------------- TELEGRAM HANDLERS ----------------

async def start(update: Update, ctx: ContextTypes.DEFAULT_TYPE):
    if not update.message:
        return

    await update.message.reply_text(
        "🔗 <b>NFT-Mask Linker</b>\n\n"
        "Команды:\n"
        "/mask — создать ссылку из двух URL\n"
        "/gen — создать ссылку по Gift ID\n\n"
        "Пример: <code>/gen 123456</code>",
        parse_mode="HTML",
    )


async def cmd_mask(update: Update, ctx: ContextTypes.DEFAULT_TYPE):
    if not update.message:
        return

    if len(ctx.args) < 2:
        await update.message.reply_text(
            "Формат:\n"
            "<code>/mask tg://send_gift?gift_id=123&amp;to=456 "
            "https://t.me/nft/SLUG</code>",
            parse_mode="HTML",
        )
        return

    tg_link, nft_url = ctx.args[0], ctx.args[1]

    try:
        if not valid_gift_link(tg_link):
            raise ValueError("Неверная ссылка tg://send_gift")

        slug = extract_nft_slug(nft_url)
        masked = build_masked_link(tg_link, slug)

        keyboard = InlineKeyboardMarkup([[
            InlineKeyboardButton("🔗 Открыть ссылку", url=masked)
        ]])

        await update.message.reply_text(
            "✅ <b>Ссылка создана</b>\n\n"
            "<b>Маскированная ссылка:</b>\n"
            f"<code>{masked}</code>\n\n"
            "<b>Целевая ссылка:</b>\n"
            f"<code>{tg_link}</code>",
            parse_mode="HTML",
            reply_markup=keyboard,
        )
    except Exception as exc:
        await update.message.reply_text(f"❌ Ошибка: {exc}")


async def cmd_gen(update: Update, ctx: ContextTypes.DEFAULT_TYPE):
    if not update.message:
        return

    if not ctx.args:
        await update.message.reply_text(
            "Формат: /gen <gift_id> [slug]"
        )
        return

    gift_id = ctx.args[0]
    if not re.fullmatch(r"[A-Za-z0-9_-]+", gift_id):
        await update.message.reply_text("❌ Неверный Gift ID")
        return

    slug = ctx.args[1] if len(ctx.args) > 1 else secrets.token_urlsafe(6)

    try:
        tg_link = f"tg://send_gift?gift_id={gift_id}&to={MY_ID}"
        masked = build_masked_link(tg_link, slug)

        keyboard = InlineKeyboardMarkup([[
            InlineKeyboardButton("🔗 Открыть ссылку", url=masked)
        ]])

        await update.message.reply_text(
            "✅ <b>Ссылка создана</b>\n\n"
            "<b>Маскированная ссылка:</b>\n"
            f"<code>{masked}</code>\n\n"
            "<b>Целевая ссылка:</b>\n"
            f"<code>{tg_link}</code>",
            parse_mode="HTML",
            reply_markup=keyboard,
        )
    except Exception as exc:
        await update.message.reply_text(f"❌ Ошибка: {exc}")


async def on_text(update: Update, ctx: ContextTypes.DEFAULT_TYPE):
    if not update.message or not update.message.text:
        return

    text = update.message.text.strip()

    if text.startswith("tg://send_gift"):
        if not valid_gift_link(text):
            await update.message.reply_text("❌ Неверная Telegram Gift ссылка")
            return

        slug = secrets.token_urlsafe(6)
        masked = build_masked_link(text, slug)

        await update.message.reply_text(
            "🔗 <b>Маскированная ссылка:</b>\n"
            f"<code>{masked}</code>",
            parse_mode="HTML",
        )


# ---------------- ASYNC STARTUP ----------------

async def async_main():
    # Flask runs in a separate thread. Telegram polling remains
    # on the main asyncio event loop.
    threading.Thread(
        target=run_flask,
        name="flask-server",
        daemon=True,
    ).start()

    print(f"HTTP server starting on port {PORT}", flush=True)

    telegram_app = Application.builder().token(BOT_TOKEN).build()

    telegram_app.add_handler(CommandHandler("start", start))
    telegram_app.add_handler(CommandHandler("mask", cmd_mask))
    telegram_app.add_handler(CommandHandler("gen", cmd_gen))
    telegram_app.add_handler(
        MessageHandler(filters.TEXT & ~filters.COMMAND, on_text)
    )

    await telegram_app.initialize()
    await telegram_app.start()

    if telegram_app.updater is None:
        raise RuntimeError("Telegram updater is not available")

    await telegram_app.updater.start_polling(
        drop_pending_updates=True
    )

    print("Telegram bot is running.", flush=True)

    try:
        # Keep the application alive while polling for updates.
        await asyncio.Event().wait()
    finally:
        print("Stopping Telegram bot...", flush=True)

        if telegram_app.updater.running:
            await telegram_app.updater.stop()

        await telegram_app.stop()
        await telegram_app.shutdown()


def main():
    asyncio.run(async_main())


if __name__ == "__main__":
    main()
