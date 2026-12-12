(() => {
  "use strict";

  const API = window.ApertureMedia ? "https://aperture-szlu.onrender.com" : "";
  const $ = (id) => document.getElementById(id);

  function notify(message) {
    const box = $("toasts");
    if (!box) {
      alert(message);
      return;
    }

    const item = document.createElement("div");
    item.className = "toast";
    item.textContent = message;
    box.appendChild(item);
    setTimeout(() => item.remove(), 4000);
  }

  function progress(percent, title) {
    const bar = $("progressBar");
    if (!bar) return;

    bar.style.display = "block";
    if ($("pTitle")) $("pTitle").textContent = title;
    if ($("pPercent")) $("pPercent").textContent = percent + "%";
    if ($("pFill")) $("pFill").style.width = percent + "%";
  }

  async function uploadFiles(files) {
    if (!files || !files.length) return;

    const form = new FormData();

    for (const file of files) {
      form.append("files", file);
    }

    try {
      progress(0, "Uploading files");

      const xhr = new XMLHttpRequest();
      xhr.open("POST", API + "/api/upload");

      xhr.upload.onprogress = (event) => {
        if (event.lengthComputable) {
          progress(
            Math.round((event.loaded / event.total) * 100),
            "Uploading files"
          );
        }
      };

      xhr.onload = () => {
        try {
          const result = JSON.parse(xhr.responseText);

          if (xhr.status < 200 || xhr.status >= 300 || result.ok === false) {
            throw new Error(result.detail || result.error || "Upload failed");
          }

          progress(100, "Upload complete");
          notify("Upload complete");

          setTimeout(() => {
            if ($("progressBar")) $("progressBar").style.display = "none";
            location.reload();
          }, 1000);
        } catch (error) {
          progress(0, "Upload failed");
          notify(error.message);
        }
      };

      xhr.onerror = () => {
        progress(0, "Upload failed");
        notify("Network error. Please try again.");
      };

      xhr.send(form);
    } catch (error) {
      progress(0, "Upload failed");
      notify(error.message);
    }
  }

  function createUploadInput() {
    const input = document.createElement("input");
    input.type = "file";
    input.accept = "image/*,video/*";
    input.multiple = true;
    input.hidden = true;

    input.addEventListener("change", () => {
      uploadFiles(input.files);
      input.value = "";
    });

    document.body.appendChild(input);
    return input;
  }

  const uploadInput = createUploadInput();

  function addUploadButton() {
    const search = $("bSearch");
    if (!search || $("bHostedUpload")) return;

    const button = document.createElement("button");
    button.id = "bHostedUpload";
    button.className = search.className;
    button.type = "button";
    button.setAttribute("aria-label", "Upload photos and videos");
    button.title = "Upload photos and videos";
    button.innerHTML = '<svg><use href="#i-plus"></use></svg>';

    button.addEventListener("click", () => uploadInput.click());
    search.insertAdjacentElement("afterend", button);
  }

  function setupDownloads() {
    document.addEventListener("click", (event) => {
      const link = event.target.closest("a[download]");
      if (!link) return;

      if (link.href.startsWith("blob:")) return;
    });
  }

  function setupProgressClose() {
    const close = $("pClose");
    if (close) {
      close.addEventListener("click", () => {
        if ($("progressBar")) $("progressBar").style.display = "none";
      });
    }
  }

  function start() {
    addUploadButton();
    setupDownloads();
    setupProgressClose();
  }

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", start);
  } else {
    start();
  }
})();
