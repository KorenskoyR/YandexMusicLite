/**
 * Yandex Music Lite — Project Website Logic
 * Modern, ultra-lightweight Vanilla ES6+ without external frameworks
 */

document.addEventListener('DOMContentLoaded', () => {
  const GITHUB_REPO = 'KorenskoyR/YandexMusicLite';
  // Keep the release page link when GitHub is unavailable or has no APK.
  const initReleaseInfo = async () => {
    try {
      const response = await fetch('https://api.github.com/repos/' + GITHUB_REPO + '/releases/latest', {
        headers: { Accept: 'application/vnd.github.v3+json' }
      });
      if (!response.ok) return;
      const release = await response.json();
      const apk = release.assets?.find(asset => asset.name.toLowerCase().endsWith('.apk'));
      if (!apk?.browser_download_url) return;
      const version = /^v?(\d+\.\d+\.\d+)$/.exec(release.tag_name);
      if (version) {
        document.querySelectorAll('.js-version-badge').forEach(badge => {
          badge.textContent = 'Версия ' + version[1];
        });
      }
      document.querySelectorAll('.js-download-btn').forEach(btn => {
        btn.href = apk.browser_download_url;
      });
    } catch {
      // The static link works without the API.
    }
  };

  // 2. Interactive Phone Mockup Screenshot Switcher
  const initScreenshotSwitcher = () => {
    const screenImg = document.getElementById('phoneScreenImg');
    const tabButtons = document.querySelectorAll('.hero-visual .tab-btn');

    if (!screenImg || !tabButtons.length) return;

    tabButtons.forEach(button => {
      button.addEventListener('click', () => {
        const targetSrc = button.getAttribute('data-screen');
        if (!targetSrc || button.classList.contains('active')) return;

        tabButtons.forEach(btn => {
          btn.classList.remove('active');
          btn.setAttribute('aria-selected', 'false');
        });
        button.classList.add('active');
        button.setAttribute('aria-selected', 'true');

        // Cross-fade animation
        screenImg.classList.add('fade-out');
        setTimeout(() => {
          screenImg.src = targetSrc;
          screenImg.onload = () => screenImg.classList.remove('fade-out');
        }, 150);
      });
    });
  };

  // 2b. Interactive Car Mode Screenshot Switcher
  const initCarModeSwitcher = () => {
    const carImg = document.getElementById('carScreenImg');
    const carSource = document.getElementById('carScreenSource');
    const carButtons = document.querySelectorAll('.car-tab-btn');

    if (!carImg || !carButtons.length) return;

    carButtons.forEach(button => {
      button.addEventListener('click', () => {
        const targetWebp = button.getAttribute('data-webp');
        const targetJpg = button.getAttribute('data-jpg');
        const targetAlt = button.getAttribute('data-alt');
        if (!targetJpg || button.classList.contains('active')) return;

        carButtons.forEach(btn => {
          btn.classList.remove('active');
          btn.setAttribute('aria-selected', 'false');
        });
        button.classList.add('active');
        button.setAttribute('aria-selected', 'true');

        carImg.classList.add('fade-out');
        setTimeout(() => {
          if (carSource && targetWebp) carSource.srcset = targetWebp;
          carImg.src = targetJpg;
          if (targetAlt) carImg.alt = targetAlt;
          if (carImg.complete) carImg.classList.remove('fade-out');
          else carImg.onload = () => carImg.classList.remove('fade-out');
        }, 150);
      });
    });
  };

  // 3. FAQ Accordion Toggle
  const initFaqAccordion = () => {
    const faqItems = document.querySelectorAll('.faq-item');

    faqItems.forEach(item => {
      const questionBtn = item.querySelector('.faq-question');
      if (!questionBtn) return;

      questionBtn.addEventListener('click', () => {
        const isCurrentActive = item.classList.contains('active');
        faqItems.forEach(other => other.classList.remove('active'));
        if (!isCurrentActive) item.classList.add('active');
      });
    });
  };

  // 4. QR Modal Handling
  const initQrModal = () => {
    const openBtn = document.getElementById('openQrBtn');
    const modal = document.getElementById('qrModal');
    const closeBtn = document.getElementById('closeQrBtn');

    if (!modal) return;

    const open = () => modal.classList.add('active');
    const close = () => modal.classList.remove('active');

    if (openBtn) openBtn.addEventListener('click', open);
    if (closeBtn) closeBtn.addEventListener('click', close);

    modal.addEventListener('click', (e) => {
      if (e.target === modal) close();
    });

    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && modal.classList.contains('active')) close();
    });
  };

  // 5. Copy the wallet address: the button says so for a moment
  const initCopyButtons = () => {
    document.querySelectorAll('.js-copy').forEach((btn) => {
      const label = btn.querySelector('.js-copy-label');
      const original = label ? label.textContent : '';
      btn.addEventListener('click', async () => {
        const text = btn.dataset.copy || '';
        let copied = false;
        try {
          await navigator.clipboard.writeText(text);
          copied = true;
        } catch {
          // An older browser: the address is selectable on the page
          const address = btn.closest('.support-card')?.querySelector('.support-address');
          if (address) {
            const range = document.createRange();
            range.selectNodeContents(address);
            const selection = window.getSelection();
            selection.removeAllRanges();
            selection.addRange(range);
          }
        }
        if (label) {
          label.textContent = copied ? 'Адрес скопирован' : 'Выделен — скопируйте';
          setTimeout(() => { label.textContent = original; }, 2500);
        }
      });
    });
  };

  // Run modules
  initReleaseInfo();
  initCopyButtons();
  initScreenshotSwitcher();
  initCarModeSwitcher();
  initFaqAccordion();
  initQrModal();
});
