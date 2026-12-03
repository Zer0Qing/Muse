function compareJson(args) {
  if (!args || typeof args.before !== "string" || typeof args.after !== "string") {
    return { error: "需要两段 JSON 字符串" };
  }
  if (args.before.length > 65536 || args.after.length > 65536) {
    return { error: "每段 JSON 最多 65536 字符" };
  }

  let before;
  let after;
  try {
    before = JSON.parse(args.before);
    after = JSON.parse(args.after);
  } catch (error) {
    return { error: "无法解析 JSON" };
  }

  const changes = [];
  const pending = [{ before, after, path: "" }];
  while (pending.length > 0) {
    const entry = pending.pop();
    const left = entry.before;
    const right = entry.after;
    if (left === right) continue;
    const comparable = left !== null && right !== null &&
      typeof left === "object" && typeof right === "object" && Array.isArray(left) === Array.isArray(right);
    if (comparable) {
      const keys = [...new Set([...Object.keys(left), ...Object.keys(right)])];
      for (const key of keys.reverse()) {
        const path = entry.path + "/" + key.replace(/~/g, "~0").replace(/\//g, "~1");
        pending.push({
          path,
          before: Object.prototype.hasOwnProperty.call(left, key) ? left[key] : undefined,
          after: Object.prototype.hasOwnProperty.call(right, key) ? right[key] : undefined,
        });
      }
      continue;
    }
    if (changes.length === 100) return { changes, truncated: true };
    const kind = left === undefined ? "added" : right === undefined ? "removed" : "changed";
    changes.push({ path: entry.path, kind });
  }
  return { changes, truncated: false };
}
