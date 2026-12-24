// Supabase Edge Function: единственная точка записи зашифрованного бандла в GitHub.
// Токен GitHub хранится только в секретах Supabase (GITHUB_TOKEN) и в клиент не попадает.
// Пользователь может читать/писать только свой файл data/u/<sha256(email)>/bundle.enc.

import { createClient } from "npm:@supabase/supabase-js@2";

const OWNER = Deno.env.get("GITHUB_OWNER") ?? "RomanLyavin";
const REPO = Deno.env.get("GITHUB_REPO") ?? "puls-cen";
const BRANCH = Deno.env.get("GITHUB_BRANCH") ?? "main";
const GITHUB_TOKEN = Deno.env.get("GITHUB_TOKEN") ?? "";
const SUPABASE_URL = Deno.env.get("SUPABASE_URL") ?? "";
const SUPABASE_ANON_KEY =
  Deno.env.get("SUPABASE_ANON_KEY") ?? Deno.env.get("SUPABASE_PUBLISHABLE_KEY") ?? "";
const MAX_BYTES = 1_400_000; // запас под лимит тела запроса Edge Functions (2 МБ в base64)

const CORS_HEADERS: Record<string, string> = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, PUT, OPTIONS",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info",
  "Access-Control-Max-Age": "86400",
};

function jsonResponse(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), {
    status,
    headers: { ...CORS_HEADERS, "Content-Type": "application/json; charset=utf-8" },
  });
}

function bytesToBase64(bytes: Uint8Array): string {
  let binary = "";
  const chunk = 0x8000;
  for (let index = 0; index < bytes.length; index += chunk) {
    binary += String.fromCharCode(...bytes.subarray(index, index + chunk));
  }
  return btoa(binary);
}

function base64ToBytes(value: string): Uint8Array {
  const binary = atob(value.replace(/\s+/g, ""));
  const bytes = new Uint8Array(binary.length);
  for (let index = 0; index < binary.length; index += 1) {
    bytes[index] = binary.charCodeAt(index);
  }
  return bytes;
}

async function sha256Hex(text: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return Array.from(new Uint8Array(digest))
    .map((byte) => byte.toString(16).padStart(2, "0"))
    .join("");
}

async function authorizedEmail(req: Request): Promise<string | null> {
  const header = req.headers.get("Authorization") ?? "";
  const token = header.startsWith("Bearer ") ? header.slice(7).trim() : "";
  if (!token || !SUPABASE_URL || !SUPABASE_ANON_KEY) return null;
  try {
    const supabase = createClient(SUPABASE_URL, SUPABASE_ANON_KEY, {
      auth: { persistSession: false, autoRefreshToken: false },
    });
    const { data, error } = await supabase.auth.getUser(token);
    if (error || !data.user?.email) return null;
    return data.user.email.trim().toLowerCase();
  } catch {
    return null;
  }
}

function githubHeaders(raw = false): Record<string, string> {
  return {
    "Authorization": `Bearer ${GITHUB_TOKEN}`,
    "Accept": raw ? "application/vnd.github.raw+json" : "application/vnd.github+json",
    "X-GitHub-Api-Version": "2022-11-28",
    "User-Agent": "PulsCen-Sync",
  };
}

function contentsUrl(path: string): string {
  const encoded = path.split("/").map(encodeURIComponent).join("/");
  return `https://api.github.com/repos/${encodeURIComponent(OWNER)}/${encodeURIComponent(REPO)}/contents/${encoded}`;
}

class GitHubError extends Error {
  status: number;
  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

async function githubGet(path: string): Promise<{ bytes: Uint8Array; sha: string } | null> {
  const response = await fetch(`${contentsUrl(path)}?ref=${encodeURIComponent(BRANCH)}`, {
    headers: githubHeaders(),
  });
  if (response.status === 404) return null;
  if (!response.ok) {
    throw new GitHubError(response.status, (await response.text()).slice(0, 300));
  }
  const meta = await response.json();
  const sha = String(meta?.sha ?? "");
  if (!sha) throw new GitHubError(502, "GitHub response without sha");
  const content = typeof meta?.content === "string" ? meta.content : "";
  if (content && meta?.encoding !== "none") {
    return { bytes: base64ToBytes(content), sha };
  }
  // Файл больше 1 МБ: contents API не отдаёт content, читаем через Git Blobs API.
  const blobResponse = await fetch(
    `https://api.github.com/repos/${encodeURIComponent(OWNER)}/${encodeURIComponent(REPO)}/git/blobs/${sha}`,
    { headers: githubHeaders(true) },
  );
  if (!blobResponse.ok) {
    throw new GitHubError(blobResponse.status, (await blobResponse.text()).slice(0, 300));
  }
  const buffer = await blobResponse.arrayBuffer();
  return { bytes: new Uint8Array(buffer), sha };
}

async function githubPut(
  path: string,
  bytes: Uint8Array,
  message: string,
  sha?: string,
): Promise<string> {
  const payload: Record<string, unknown> = {
    message,
    content: bytesToBase64(bytes),
    branch: BRANCH,
  };
  if (sha) payload.sha = sha;
  const response = await fetch(contentsUrl(path), {
    method: "PUT",
    headers: { ...githubHeaders(), "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  });
  if (response.ok) {
    const result = await response.json();
    return String(result?.content?.sha ?? "");
  }
  const text = (await response.text()).slice(0, 300);
  if (response.status === 409 || (response.status === 422 && /sha/i.test(text))) {
    throw new GitHubError(409, "conflict");
  }
  throw new GitHubError(response.status, text);
}

Deno.serve(async (req: Request): Promise<Response> => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS_HEADERS });
  try {
    if (!GITHUB_TOKEN) {
      return jsonResponse({ error: "server_not_configured", message: "GITHUB_TOKEN не задан" }, 500);
    }
    const email = await authorizedEmail(req);
    if (!email) {
      return jsonResponse({ error: "unauthorized", message: "Нужна авторизация" }, 401);
    }
    const uid = await sha256Hex(email);
    const expectedPath = `data/u/${uid}/bundle.enc`;

    if (req.method === "GET") {
      const url = new URL(req.url);
      const rawPath = url.searchParams.get("path") ?? "";
      const path = rawPath.trim();
      if (!/^data\/u\/[0-9a-f]{64}\/bundle\.enc$/.test(path)) {
        return jsonResponse({ error: "bad_path", message: "Недопустимый путь" }, 400);
      }
      if (path !== expectedPath) {
        return jsonResponse({ error: "forbidden", message: "Чужой аккаунт" }, 403);
      }
      const file = await githubGet(path);
      if (!file) return jsonResponse({ error: "not_found" }, 404);
      return jsonResponse({
        contentBase64: bytesToBase64(file.bytes),
        sha: file.sha,
        size: file.bytes.length,
      });
    }

    if (req.method === "PUT") {
      let body: Record<string, unknown>;
      try {
        body = await req.json();
      } catch {
        return jsonResponse({ error: "bad_json", message: "Ожидается JSON" }, 400);
      }
      const path = String(body.path ?? "").trim();
      if (path !== expectedPath) {
        return jsonResponse({ error: "forbidden", message: "Недопустимый путь" }, 403);
      }
      const contentBase64 = body.contentBase64;
      if (typeof contentBase64 !== "string" || !contentBase64) {
        return jsonResponse({ error: "bad_body", message: "Нет содержимого" }, 400);
      }
      if (contentBase64.length > Math.ceil(MAX_BYTES * 4 / 3) + 16) {
        return jsonResponse({ error: "too_large", message: "Файл слишком большой" }, 413);
      }
      let bytes: Uint8Array;
      try {
        bytes = base64ToBytes(contentBase64);
      } catch {
        return jsonResponse({ error: "bad_body", message: "Некорректный Base64" }, 400);
      }
      if (bytes.length === 0 || bytes.length > MAX_BYTES) {
        return jsonResponse({ error: "too_large", message: "Недопустимый размер файла" }, 413);
      }
      const message = String(body.message ?? "Update price pulse data").trim().slice(0, 200) ||
        "Update price pulse data";
      const sha = typeof body.sha === "string" && body.sha.trim()
        ? body.sha.trim()
        : undefined;
      try {
        const newSha = await githubPut(path, bytes, message, sha);
        return jsonResponse({ sha: newSha }, 200);
      } catch (error) {
        if (error instanceof GitHubError) {
          if (error.status === 409) {
            return jsonResponse({
              error: sha ? "conflict" : "exists",
              message: sha ? "Файл уже изменён" : "Файл уже существует",
            }, 409);
          }
          if (error.status === 401 || error.status === 403) {
            return jsonResponse({ error: "github_denied", message: "GitHub отклонил запись" }, 502);
          }
          if (error.status === 413 || error.status === 422) {
            return jsonResponse({ error: "rejected", message: "GitHub отклонил файл" }, 422);
          }
        }
        throw error;
      }
    }

    return jsonResponse({ error: "method_not_allowed" }, 405);
  } catch (error) {
    console.error("puls-cen-sync error", error instanceof Error ? error.message : String(error));
    return jsonResponse({ error: "internal", message: "Внутренняя ошибка синхронизации" }, 500);
  }
});
