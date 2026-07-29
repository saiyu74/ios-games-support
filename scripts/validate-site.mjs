import fs from "node:fs";
import path from "node:path";
import process from "node:process";

const root = path.resolve(process.argv[2] ?? "docs");
const htmlFiles = [];

function walk(directory) {
  for (const entry of fs.readdirSync(directory, { withFileTypes: true })) {
    const target = path.join(directory, entry.name);
    if (entry.isDirectory()) walk(target);
    if (entry.isFile() && entry.name.endsWith(".html")) htmlFiles.push(target);
  }
}

walk(root);
const failures = [];

for (const file of htmlFiles) {
  const html = fs.readFileSync(file, "utf8");
  if (!/^<!doctype html>/i.test(html)) failures.push(`${file}: doctypeがありません`);
  if (!/<html lang="ja">/.test(html)) failures.push(`${file}: lang=jaがありません`);
  if (!/<meta name="viewport"/.test(html)) failures.push(`${file}: viewportがありません`);
  if (!/href="#main"/.test(html) && !file.endsWith("404.html")) {
    failures.push(`${file}: スキップリンクがありません`);
  }
  if (/\{\{[A-Z0-9_]+\}\}/.test(html)) {
    failures.push(`${file}: 未置換のテンプレート変数があります`);
  }

  for (const match of html.matchAll(/(?:href|src)="([^"]+)"/g)) {
    const reference = match[1];
    if (/^(?:https?:|mailto:|#|\/)/.test(reference)) continue;
    let target = path.resolve(path.dirname(file), reference);
    if (reference.endsWith("/")) target = path.join(target, "index.html");
    if (!fs.existsSync(target)) failures.push(`${file}: リンク切れ ${reference}`);
  }
}

if (failures.length > 0) {
  console.error(failures.join("\n"));
  process.exit(1);
}

console.log(`OK: ${htmlFiles.length} HTML files`);
