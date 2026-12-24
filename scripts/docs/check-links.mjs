import { readdir, readFile } from "node:fs/promises";
import { extname, relative, resolve, dirname, sep, basename } from "node:path";
import { fileURLToPath } from "node:url";

const root = resolve(fileURLToPath(new URL("../../docs/", import.meta.url)));
const files = [];

async function walk(directory) {
  for (const entry of await readdir(directory, { withFileTypes: true })) {
    const path = resolve(directory, entry.name);
    if (entry.isDirectory()) await walk(path);
    else if (entry.isFile()) files.push(path);
  }
}

await walk(root);
const pages = new Map();
const errors = [];
const show = (path) => relative(root, path) || ".";

for (const path of files.filter((file) => extname(file) === ".html")) {
  const html = await readFile(path, "utf8");
  const anchors = new Set([...html.matchAll(/\b(?:id|name)\s*=\s*["']([^"']+)["']/gi)].map((match) => match[1]));
  pages.set(path, { html, anchors });
}

function checkReference(from, value, kind) {
  const reference = value.trim();
  if (!reference || /^(?:[a-z][a-z\d+.-]*:|\/\/)/i.test(reference)) return;
  let decoded;
  try { decoded = decodeURIComponent(reference); } catch { decoded = reference; }
  const hashAt = decoded.indexOf("#");
  const targetPart = hashAt < 0 ? decoded : decoded.slice(0, hashAt);
  const fragment = hashAt < 0 ? "" : decoded.slice(hashAt + 1);
  let target;
  try { target = targetPart ? resolve(dirname(from), targetPart) : from; }
  catch { errors.push(`${show(from)}: invalid ${kind} ${value}`); return; }
  if (!target.startsWith(`${root}${sep}`) && target !== root) {
    errors.push(`${show(from)}: ${kind} escapes docs/: ${value}`);
    return;
  }
  if (!files.includes(target)) {
    errors.push(`${show(from)}: missing ${kind} target ${value}`);
    return;
  }
  if (fragment && pages.has(target) && !pages.get(target).anchors.has(fragment)) {
    errors.push(`${show(from)}: missing fragment #${fragment} in ${show(target)}`);
  }
}

for (const path of files) {
  const ext = extname(path).toLowerCase();
  if (![".html", ".css", ".js"].includes(ext)) continue;
  const source = pages.get(path)?.html ?? await readFile(path, "utf8");
  if (ext === ".html") {
    for (const match of source.matchAll(/\b(href|src|poster)\s*=\s*["']([^"']+)["']/gi)) {
      checkReference(path, match[2], match[1].toLowerCase());
    }
  } else if (ext === ".css") {
    for (const match of source.matchAll(/url\(\s*["']?([^"')]+)["']?\s*\)/gi)) checkReference(path, match[1], "asset");
  } else if (path.includes(`${resolve(root, "demos")}${sep}`) && basename(path) === "demo.js") {
    for (const match of source.matchAll(/\bclip\s*:\s*(\[[^\]]+\]|["'][^"']+["'])/g)) {
      const values = match[1].startsWith("[") ? [...match[1].matchAll(/["']([^"']+)["']/g)].map((item) => item[1]) : [match[1].slice(1, -1)];
      for (const value of values) checkReference(path, value, "demo clip");
    }
  }
}

if (errors.length) {
  console.error(`Found ${errors.length} broken docs reference${errors.length === 1 ? "" : "s"}:`);
  for (const error of errors) console.error(`- ${error}`);
  process.exitCode = 1;
} else {
  console.log(`Checked ${pages.size} HTML pages and local assets: all links, fragments, and media references resolve.`);
}
