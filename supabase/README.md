# Supabase: настройка Puls Cen

Приложение использует Supabase Auth (подтверждение почты кодом) и Edge Function
`puls-cen-sync` для записи зашифрованного бандла в GitHub. В APK попадают только
`SUPABASE_URL` и publishable key; `service_role` и GitHub-токен в клиент не попадают.

## 1. Проект и ключи

1. Создайте отдельный проект Supabase для Puls Cen.
2. Project Settings → API Keys: скопируйте `sb_publishable_...` (не `service_role`).
3. В `local.properties` (файл не коммитится):

```properties
SUPABASE_URL=https://<PROJECT-ID>.supabase.co
SUPABASE_PUBLISHABLE_KEY=sb_publishable_...
```

Без этих значений приложение работает в локальном режиме (регистрация без почты,
синхронизация недоступна).

## 2. Authentication → Email

- Sign In / Providers → Email: включён; **Confirm email = ON**.
- Authentication → URL Configuration:
  - Site URL: `https://romanlyavin.github.io/puls-cen/`
  - Redirect URLs: `https://romanlyavin.github.io/puls-cen/*`
- Для писем любым пользователям нужен свой SMTP: Authentication → SMTP Settings
  (у бесплатной встроенной почты лимит 2 письма/час и только участникам Team).
- После подключения SMTP в Authentication → Email Templates → **Confirm signup**
  вставьте шаблон с кодом (и при желании ссылкой):

```html
<h2>Подтверждение регистрации «Пульс цен»</h2>
<p>Ваш код подтверждения: <strong>{{ .Token }}</strong></p>
<p>Введите код в приложении «Пульс цен». Никому не сообщайте код.</p>
```

## 3. Edge Function `puls-cen-sync`

Файл: `supabase/functions/puls-cen-sync/index.ts`.

### Через дашборд

1. Edge Functions → Create a new function → имя `puls-cen-sync`.
2. Вставьте содержимое `index.ts` и нажмите Deploy.
3. В настройках функции отключите **Enforce JWT verification** (функция сама
   проверяет токен пользователя через `supabase.auth.getUser`).
4. Edge Functions → Secrets (или Project Settings → Edge Functions → Secrets):
   - `GITHUB_TOKEN` — fine-grained PAT только с правом `Contents: Read and write`
     на репозиторий `RomanLyavin/puls-cen` (создайте отдельный, не из APK);
   - `GITHUB_OWNER=RomanLyavin`
   - `GITHUB_REPO=puls-cen`
   - `GITHUB_BRANCH=main`

### Через CLI (если установлен Supabase CLI)

```powershell
supabase login
supabase link --project-ref <PROJECT-ID>
supabase secrets set GITHUB_TOKEN=... GITHUB_OWNER=RomanLyavin GITHUB_REPO=puls-cen GITHUB_BRANCH=main
supabase functions deploy puls-cen-sync --no-verify-jwt
```

### Что проверяет функция

- JWT пользователя Supabase и его email;
- путь строго `data/u/<sha256(email)>/bundle.enc` (чужой файл недоступен);
- размер тела до 1,4 МБ (запас под лимит тела Edge Functions; текущий бандл ~40 КБ);
- чтение файлов любого размера через Git Blobs API (обход лимита 1 МБ Contents API);
- секреты не логируются, тела запросов не логируются.

## 4. Проверка

1. Соберите приложение с `SUPABASE_URL` и publishable key.
2. Зарегистрируйтесь на email, который добавлен в Team проекта (или после
   настройки SMTP — на любой адрес), введите код из письма.
3. В репозитории должен появиться `data/u/<uid>/bundle.enc`.
4. Войдите на другом устройстве тем же email и паролем — данные расшифруются.
5. Проверьте смену пароля в профиле: бандл перешифровывается, вход со старым
   паролем не проходит.
