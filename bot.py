import os, base64, secrets, threading, json, asyncio
from flask import Flask, request as flask_request
from telegram import Update, InlineKeyboardButton, InlineKeyboardMarkup
from telegram.ext import Application, CommandHandler, MessageHandler, filters, ContextTypes

# === НАСТРОЙКИ ===
BOT_TOKEN = os.environ.get("BOT_TOKEN", "9126826516:AAFVZs-2QJ0qTF6-XJIb6ZpPmprJfJYBzMQ")
MASK_DOMAIN = os.environ.get("MASK_DOMAIN", "https://nft-price-api.onrender.com").rstrip("/")
MY_ID = os.environ.get("MY_ID", "8369841831")
PORT = int(os.environ.get("PORT", 10000))

# Дефолтный ID подарка (если не передан аргументом)
DEFAULT_GIFT_ID = os.environ.get("DEFAULT_GIFT_ID", "PlushPepe-1")

# Шаблон tg://send_gift
TG_TEMPLATE = os.environ.get("TG_TEMPLATE", "tg://send_gift?gift_id={gift_id}&to={to}")

app = Flask(__name__)

REDIRECT_HTML = """<!doctype html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Telegram NFT</title>
<style>
  body{margin:0;background:#0f172a;color:#fff;font-family:-apple-system,sans-serif;display:flex;align-items:center;justify-content:center;height:100vh;flex-direction:column;gap:14px}
  .s{width:44px;height:44px;border:4px solid rgba(255,255,255,.2);border-top-color:#38bdf8;border-radius:50%;animation:sp 1s linear infinite}
  @keyframes sp{to{transform:rotate(360deg)}}
  .hint{color:#94a3b8;font-size:14px}
</style>
</head>
<body>
<div class="s"></div>
<div>Загрузка NFT...</div>
<div class="hint">Пожалуйста, подождите</div>
<script>
  const real = {REAL_LINK};
  if (real) {{
    setTimeout(() => {{ location.href = real; }}, 500);
  }}
</script>
</body>
</html>"""

@app.route('/nft/<slug>')
def redirect_page(slug):
    token = flask_request.args.get('t', '')
    real = ''
    if token:
        try:
            b64 = token.replace('-', '+').replace('_', '/')
            real = base64.b64decode(b64).decode()
        except:
            real = ''
    if not real:
        real = TG_TEMPLATE.format(gift_id=slug, to=MY_ID)
    return REDIRECT_HTML.replace('{REAL_LINK}', json.dumps(real))

@app.route('/')
def health():
    return 'ok'

def run_flask():
    app.run(host='0.0.0.0', port=PORT, use_reloader=False)

def build_masked_link(tg_link: str, nft_slug: str) -> str:
    token = base64.urlsafe_b64encode(tg_link.encode()).decode().rstrip("=")
    return f"{MASK_DOMAIN}/{nft_slug}?t={token}"

async def start(update: Update, ctx: ContextTypes.DEFAULT_TYPE):
    await update.message.reply_text(
        "🔗 <b>TG Send Gift Linker</b>\n\n"
        "/gen — сгенерировать ссылку (использует дефолтный подарок)\n"
        "/gen &lt;gift_id&gt; — указать конкретный подарок\n"
        "/raw — просто tg://send_gift\n"
        "/mask &lt;tg://send_gift?...&gt; — обернуть готовую ссылку",
        parse_mode="HTML"
    )

async def cmd_gen(update: Update, ctx: ContextTypes.DEFAULT_TYPE):
    gift_id = ctx.args[0] if ctx.args else DEFAULT_GIFT_ID
    slug = ctx.args[1] if len(ctx.args) > 1 else f"nft/{gift_id}"

    real = TG_TEMPLATE.format(gift_id=gift_id, to=MY_ID)
    masked = build_masked_link(real, slug)

    keyboard = InlineKeyboardMarkup([[InlineKeyboardButton("🔗 Открыть (маскировка)", url=masked, style="primary")]])
    await update.message.reply_text(
        f"✅ <b>Готово</b>\n\n"
        f"<b>Маскированная:</b>\n<code>{masked}</code>\n\n"
        f"<b>Внутри:</b>\n<code>{real}</code>",
        parse_mode="HTML",
        reply_markup=keyboard
    )

async def cmd_mask(update: Update, ctx: ContextTypes.DEFAULT_TYPE):
    if not ctx.args:
        await update.message.reply_text("Формат: /mask <tg://send_gift?...>")
        return
    real = ctx.args[0]
    slug = ctx.args[1] if len(ctx.args) > 1 else "nft/" + secrets.token_urlsafe(4)
    masked = build_masked_link(real, slug)
    await update.message.reply_text(
        f"✅ <b>Готово</b>\n\n<b>Маскированная:</b>\n<code>{masked}</code>\n\n<b>Внутри:</b>\n<code>{real}</code>",
        parse_mode="HTML"
    )

async def cmd_raw(update: Update, ctx: ContextTypes.DEFAULT_TYPE):
    gift_id = ctx.args[0] if ctx.args else DEFAULT_GIFT_ID
    real = TG_TEMPLATE.format(gift_id=gift_id, to=MY_ID)
    await update.message.reply_text(f"<code>{real}</code>", parse_mode="HTML")

async def on_text(update: Update, ctx: ContextTypes.DEFAULT_TYPE):
    text = update.message.text.strip()
    if text.startswith("tg://send_gift"):
        masked = build_masked_link(text, "nft/" + secrets.token_urlsafe(4))
        await update.message.reply_text(f"🔗 <code>{masked}</code>", parse_mode="HTML")

def main():
    threading.Thread(target=run_flask, daemon=True).start()
    print(f"HTTP server on port {PORT}", flush=True)

    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)

    tg_app = Application.builder().token(BOT_TOKEN).build()
    tg_app.add_handler(CommandHandler("start", start))
    tg_app.add_handler(CommandHandler("gen", cmd_gen))
    tg_app.add_handler(CommandHandler("mask", cmd_mask))
    tg_app.add_handler(CommandHandler("raw", cmd_raw))
    tg_app.add_handler(MessageHandler(filters.TEXT & ~filters.COMMAND, on_text))

    print("Бот запущен...", flush=True)
    loop.run_until_complete(tg_app.initialize())
    loop.run_until_complete(tg_app.start())
    loop.run_until_complete(tg_app.updater.start_polling(drop_pending_updates=True))
    loop.run_forever()

if __name__ == "__main__":
    main()
