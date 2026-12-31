(() => {
  const root = document.documentElement;
  const themeBtn = document.getElementById("theme-toggle");
  const savedTheme = localStorage.getItem("botix_site_theme");
  if (savedTheme === "light" || savedTheme === "dark") {
    root.setAttribute("data-theme", savedTheme);
  }

  if (themeBtn) {
    themeBtn.addEventListener("click", () => {
      const next = root.getAttribute("data-theme") === "dark" ? "light" : "dark";
      root.setAttribute("data-theme", next);
      localStorage.setItem("botix_site_theme", next);
    });
  }

  const tabs = Array.from(document.querySelectorAll(".preview-tab"));
  const previewImg = document.getElementById("preview-image");
  const previewCaption = document.getElementById("preview-caption");

  tabs.forEach((tab) => {
    tab.addEventListener("click", () => {
      tabs.forEach((t) => {
        t.classList.remove("is-active");
        t.setAttribute("aria-selected", "false");
      });
      tab.classList.add("is-active");
      tab.setAttribute("aria-selected", "true");
      if (previewImg) {
        previewImg.style.opacity = "0.6";
        previewImg.src = tab.dataset.img;
        previewImg.alt = `Botix ${tab.textContent.trim()} screenshot on Android`;
        previewImg.onload = () => {
          previewImg.style.opacity = "1";
        };
      }
      if (previewCaption) {
        previewCaption.textContent = tab.dataset.caption || "";
      }
    });
  });

  const toastEl = document.getElementById("toast");
  let toastTimer = null;
  function showToast(msg) {
    if (!toastEl) return;
    toastEl.textContent = msg;
    toastEl.hidden = false;
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(() => {
      toastEl.hidden = true;
    }, 2200);
  }

  document.querySelectorAll(".copy-btn").forEach((btn) => {
    btn.addEventListener("click", async () => {
      const text = btn.getAttribute("data-copy") || "";
      if (!text) return;
      try {
        await navigator.clipboard.writeText(text);
        showToast("Copied to clipboard");
      } catch (_) {
        showToast("Copy unavailable in this browser");
      }
    });
  });

  const filterInput = document.getElementById("doc-filter");
  const articles = Array.from(document.querySelectorAll(".doc-article"));
  const tocLinks = Array.from(document.querySelectorAll("#doc-toc a"));
  const docEmpty = document.getElementById("doc-empty");
  const docResetBtn = document.getElementById("doc-reset-btn");

  function applyDocFilter() {
    if (!filterInput) return;
    const q = filterInput.value.trim().toLowerCase();
    let visibleCount = 0;
    articles.forEach((art) => {
      const haystack = `${art.textContent} ${art.dataset.keywords || ""}`.toLowerCase();
      const match = !q || haystack.includes(q);
      art.hidden = !match;
      if (match) visibleCount++;
    });
    tocLinks.forEach((link) => {
      const targetId = (link.getAttribute("href") || "").replace("#", "");
      const targetArt = document.getElementById(targetId);
      link.style.display = targetArt && targetArt.hidden ? "none" : "";
    });
    if (docEmpty) docEmpty.hidden = visibleCount > 0;
  }

  if (filterInput) {
    filterInput.addEventListener("input", applyDocFilter);
  }
  if (docResetBtn && filterInput) {
    docResetBtn.addEventListener("click", () => {
      filterInput.value = "";
      applyDocFilter();
      filterInput.focus();
    });
  }

  if ("IntersectionObserver" in window && articles.length && tocLinks.length) {
    const observer = new IntersectionObserver(
      (entries) => {
        const visible = entries
          .filter((e) => e.isIntersecting)
          .sort((a, b) => a.boundingClientRect.top - b.boundingClientRect.top)[0];
        if (!visible) return;
        const activeHref = `#${visible.target.id}`;
        tocLinks.forEach((a) => {
          a.classList.toggle("is-current", a.getAttribute("href") === activeHref);
        });
      },
      { rootMargin: "-90px 0px -60% 0px", threshold: 0.05 }
    );
    articles.forEach((art) => observer.observe(art));
  }

  // Hydrate newer GitHub release download links automatically only on the download landing page
  const releaseMeta = document.getElementById("release-meta");
  if (releaseMeta) {
    fetch("https://api.github.com/repos/algospider/Botix-Studio/releases/latest")
      .then((res) => (res.ok ? res.json() : null))
      .then((rel) => {
        if (!rel || !Array.isArray(rel.assets)) return;
        const apk = rel.assets.find((a) => a.name && a.name.endsWith(".apk"));
        if (!apk || !apk.browser_download_url) return;
        const sizeMiB = `${(apk.size / (1024 * 1024)).toFixed(1)} MiB`;
        const heroLink = document.getElementById("hero-download-link");
        const heroLabel = heroLink?.querySelector("span");
        const cardLink = document.getElementById("card-download-link");
        const heroSize = document.getElementById("hero-apk-size");
        const releaseTitle = document.getElementById("release-title");
        const digestEl = document.getElementById("apk-sha256");

        if (heroLink) heroLink.href = apk.browser_download_url;
        if (heroLabel && rel.tag_name) {
          heroLabel.textContent = `Download Botix ${rel.tag_name} APK`;
        }
        if (cardLink) {
          cardLink.href = apk.browser_download_url;
          cardLink.textContent = `Download APK (${sizeMiB})`;
        }
        if (heroSize) heroSize.textContent = `${sizeMiB} · Universal ABIs`;
        if (releaseTitle && rel.name) releaseTitle.textContent = rel.name;
        if (apk.name) {
          const suffix =
            rel.tag_name === "v2.2.0"
              ? " · Version Code 3 · APK Signature Scheme v2"
              : " · APK Signature Scheme v2";
          releaseMeta.textContent = "Artifact: ";
          const codeEl = document.createElement("code");
          codeEl.textContent = apk.name;
          releaseMeta.appendChild(codeEl);
          releaseMeta.appendChild(document.createTextNode(suffix));
        }
        if (digestEl && typeof apk.digest === "string" && apk.digest.startsWith("sha256:")) {
          const cleanHex = apk.digest.slice("sha256:".length);
          digestEl.textContent = cleanHex;
          const copyBtn = digestEl.closest(".checksum-box")?.querySelector(".copy-btn");
          if (copyBtn) copyBtn.setAttribute("data-copy", cleanHex);
        }
      })
      .catch(() => {});
  }
})();
