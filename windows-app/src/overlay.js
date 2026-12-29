// Renders translated text blocks directly at OCR bounding boxes with NO background color.
// Each block: { text, x, y, width, height, fontSize, luminance }
const root = document.getElementById("overlay-root");

export function renderTranslations(blocks) {
  root.textContent = "";
  for (const item of blocks) {
    const el = document.createElement("div");
    const toneClass = (item.luminance ?? 0) > 128 ? "tone-dark" : "tone-light";
    el.className = `translated-block ${toneClass}`;
    el.textContent = item.text;
    el.style.left = `${item.x}px`;
    el.style.top = `${item.y}px`;
    el.style.maxWidth = `${Math.max(item.width, 80)}px`;
    el.style.fontSize = `${Math.max(item.fontSize || item.height * 0.82, 12)}px`;
    root.appendChild(el);
  }
}

export function clearOverlay() {
  root.textContent = "";
}

// Expose global hook for Tauri event bridge
window.__OVERLAY__ = { renderTranslations, clearOverlay };
