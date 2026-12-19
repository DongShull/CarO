/* CarO 官网 — 原生 JS，无依赖。
   主题切换 / 页头与导航 / 滚动入场 / 车机示意动效 / 连接方式 / 协议架构 / 复制命令 */
(() => {
  "use strict";

  const root = document.documentElement;
  const $ = (selector, scope = document) => scope.querySelector(selector);
  const $$ = (selector, scope = document) => Array.from(scope.querySelectorAll(selector));
  const onMediaChange = (mq, handler) => {
    if (mq.addEventListener) mq.addEventListener("change", handler);
    else mq.addListener(handler);
  };

  const reducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)");
  const finePointer = window.matchMedia("(hover: hover) and (pointer: fine)");
  const wideScreen = window.matchMedia("(min-width: 901px)");

  /* ---------- 主题 ---------- */
  const THEME_KEY = "caro-theme";
  const THEME_COLORS = { dark: "#08090c", light: "#f7f7f8" };
  const themeToggle = $("#themeToggle");
  const metaTheme = $('meta[name="theme-color"]');

  const currentTheme = () => (root.getAttribute("data-theme") === "light" ? "light" : "dark");

  function renderTheme(theme) {
    root.setAttribute("data-theme", theme);
    if (metaTheme) metaTheme.setAttribute("content", THEME_COLORS[theme]);
    if (themeToggle) {
      themeToggle.setAttribute("aria-label", theme === "light" ? "切换到深色主题" : "切换到浅色主题");
      themeToggle.title = theme === "light" ? "切换到深色主题" : "切换到浅色主题";
    }
  }

  // 未手动选择过主题时，跟随系统昼夜切换
  onMediaChange(window.matchMedia("(prefers-color-scheme: light)"), (event) => {
    let saved = null;
    try { saved = localStorage.getItem(THEME_KEY); } catch (_) { /* 存储不可用 */ }
    if (saved !== "light" && saved !== "dark") renderTheme(event.matches ? "light" : "dark");
  });

  function setTheme(next, origin) {
    if (next === currentTheme()) return;
    const commit = () => {
      renderTheme(next);
      try { localStorage.setItem(THEME_KEY, next); } catch (_) { /* 存储不可用 */ }
    };

    // 支持时以按钮为圆心做圆形展开
    if (document.startViewTransition && origin && !reducedMotion.matches) {
      const rect = origin.getBoundingClientRect();
      const x = rect.left + rect.width / 2;
      const y = rect.top + rect.height / 2;
      root.style.setProperty("--tx", `${x.toFixed(1)}px`);
      root.style.setProperty("--ty", `${y.toFixed(1)}px`);
      root.style.setProperty("--tr", `${Math.hypot(Math.max(x, window.innerWidth - x), Math.max(y, window.innerHeight - y)).toFixed(0)}px`);
      const cleanup = () => {
        root.style.removeProperty("--tx");
        root.style.removeProperty("--ty");
        root.style.removeProperty("--tr");
      };
      // 过渡被新的过渡打断时 finished 会 reject，这里两种结果都只做清理
      document.startViewTransition(commit).finished.then(cleanup, cleanup);
    } else {
      commit();
    }
  }

  if (themeToggle) {
    renderTheme(currentTheme());
    themeToggle.addEventListener("click", () => setTheme(currentTheme() === "light" ? "dark" : "light", themeToggle));
  }

  /* ---------- 页头与导航 ---------- */
  const header = $("#siteHeader");
  const nav = $("#siteNav");
  const menuToggle = $("#menuToggle");
  const navLinks = nav ? $$('a[href^="#"]', nav) : [];
  const navIndicator = nav ? $(".nav-indicator", nav) : null;
  const spySections = navLinks
    .map((link) => document.getElementById(link.getAttribute("href").slice(1)))
    .filter(Boolean);
  let activeLink = null;

  function placeIndicator(link) {
    if (!navIndicator) return;
    if (!link) {
      navIndicator.classList.remove("show");
      return;
    }
    navIndicator.style.width = `${link.offsetWidth}px`;
    navIndicator.style.transform = `translateX(${link.offsetLeft}px)`;
    navIndicator.classList.add("show");
  }

  function updateChrome() {
    if (header) header.classList.toggle("scrolled", window.scrollY > 12);

    let current = null;
    const line = window.scrollY + window.innerHeight * 0.38;
    for (const section of spySections) {
      if (section.offsetTop <= line) current = section;
      else break;
    }
    const link = current
      ? navLinks.find((item) => item.getAttribute("href") === `#${current.id}`) || null
      : null;
    if (link !== activeLink) {
      activeLink = link;
      navLinks.forEach((item) => item.classList.toggle("active", item === link));
    }
    placeIndicator(link);
  }

  let ticking = false;
  const scheduleChrome = () => {
    if (ticking) return;
    ticking = true;
    requestAnimationFrame(() => {
      ticking = false;
      updateChrome();
    });
  };
  window.addEventListener("scroll", scheduleChrome, { passive: true });
  window.addEventListener("resize", scheduleChrome);
  scheduleChrome();

  function setMenu(open, restoreFocus) {
    if (!nav || !menuToggle) return;
    nav.classList.toggle("open", open);
    menuToggle.setAttribute("aria-expanded", String(open));
    menuToggle.setAttribute("aria-label", open ? "关闭导航菜单" : "打开导航菜单");
    if (restoreFocus) menuToggle.focus();
    // 展开后把焦点移入菜单：导航在 DOM 中位于按钮之前，否则 Tab 会直接跳回页面内容
    if (open) {
      const firstLink = nav.querySelector("a");
      if (firstLink) firstLink.focus();
    }
  }

  if (nav && menuToggle) {
    menuToggle.addEventListener("click", () => setMenu(!nav.classList.contains("open"), false));
    nav.addEventListener("click", (event) => {
      if (event.target.closest("a")) setMenu(false, false);
    });
    document.addEventListener("click", (event) => {
      if (!nav.classList.contains("open")) return;
      if (!nav.contains(event.target) && !menuToggle.contains(event.target)) setMenu(false, false);
    });
    document.addEventListener("keydown", (event) => {
      if (event.key === "Escape" && nav.classList.contains("open")) setMenu(false, true);
    });
  }

  /* ---------- 滚动入场 ---------- */
  const revealTargets = $$(".reveal");
  if ("IntersectionObserver" in window && !reducedMotion.matches) {
    const revealObserver = new IntersectionObserver(
      (entries) => {
        for (const entry of entries) {
          if (!entry.isIntersecting) continue;
          entry.target.classList.add("visible");
          revealObserver.unobserve(entry.target);
        }
      },
      { rootMargin: "0px 0px -8% 0px", threshold: 0.08 }
    );
    revealTargets.forEach((element) => revealObserver.observe(element));

    // 兜底：首屏内的元素若因故未触发观察回调，加载后直接显示，避免内容一直隐藏
    window.setTimeout(() => {
      revealTargets.forEach((element) => {
        if (element.classList.contains("visible")) return;
        const rect = element.getBoundingClientRect();
        if (rect.top < window.innerHeight && rect.bottom > 0) element.classList.add("visible");
      });
    }, 1500);
  } else {
    revealTargets.forEach((element) => element.classList.add("visible"));
  }

  /* ---------- 指针交互：卡片追光 / 车机微倾 ---------- */
  if (finePointer.matches && !reducedMotion.matches) {
    $$(".bento-card").forEach((card) => {
      card.addEventListener("pointermove", (event) => {
        const rect = card.getBoundingClientRect();
        card.style.setProperty("--mx", `${(event.clientX - rect.left).toFixed(0)}px`);
        card.style.setProperty("--my", `${(event.clientY - rect.top).toFixed(0)}px`);
      });
    });

    const heroVisual = $("#heroVisual");
    const device = $("#heroDevice");
    if (heroVisual && device) {
      let frame = 0;
      heroVisual.addEventListener("pointermove", (event) => {
        if (!wideScreen.matches || frame) return;
        frame = requestAnimationFrame(() => {
          frame = 0;
          const rect = heroVisual.getBoundingClientRect();
          const x = (event.clientX - rect.left) / rect.width - 0.5;
          const y = (event.clientY - rect.top) / rect.height - 0.5;
          heroVisual.classList.add("is-tilting");
          device.style.transform = `rotateX(${(1.5 - y * 4).toFixed(2)}deg) rotateY(${(-3 + x * 5).toFixed(2)}deg)`;
        });
      });
      const resetTilt = () => {
        if (!wideScreen.matches) device.style.transform = "";
        heroVisual.classList.remove("is-tilting");
      };
      heroVisual.addEventListener("pointerleave", resetTilt);
      onMediaChange(wideScreen, resetTilt);
    }
  }

  /* ---------- 车机示意：待连接 → 连接中 → 已连接 ---------- */
  const heroDevice = $("#heroDevice");
  if (heroDevice) {
    const copy = {
      idle: { pill: "待连接", title: "准备连接", hint: "点击开始无线连接，或直接接入数据线投屏", button: "开始连接" },
      connecting: { pill: "连接中…", title: "正在连接", hint: "正在通过 5 GHz 直连搜索手机", button: "连接中" },
      live: { pill: "已连接 · HiCar", title: "", hint: "", button: "" }
    };
    const durations = { idle: 2600, connecting: 2000, live: 5200 };
    const pill = $("[data-state-text]", heroDevice);
    const title = $("[data-title]", heroDevice);
    const hint = $("[data-hint]", heroDevice);
    const button = $("[data-btn]", heroDevice);

    const showState = (state) => {
      heroDevice.setAttribute("data-state", state);
      const text = copy[state];
      if (pill) pill.textContent = text.pill;
      if (title) title.textContent = text.title;
      if (hint) hint.textContent = text.hint;
      if (button) button.textContent = text.button;
      heroDevice.setAttribute(
        "aria-label",
        state === "live"
          ? "CarO 车机界面示意：已连接 HiCar，显示导航与媒体画面"
          : "CarO 车机界面示意：等待连接手机"
      );
    };

    const step = () => {
      const next = heroDevice.getAttribute("data-state") === "idle" ? "connecting" : heroDevice.getAttribute("data-state") === "connecting" ? "live" : "idle";
      showState(next);
      timer = window.setTimeout(step, durations[next]);
    };

    let timer = 0;
    const play = () => {
      if (timer) return;
      timer = window.setTimeout(step, durations[heroDevice.getAttribute("data-state")] || 1200);
    };
    const pause = () => {
      window.clearTimeout(timer);
      timer = 0;
    };

    if (reducedMotion.matches || !("IntersectionObserver" in window)) {
      showState("live"); // 减少动态效果时直接呈现最终画面
    } else {
      const visibility = new IntersectionObserver(
        (entries) => entries.forEach((entry) => (entry.isIntersecting ? play() : pause())),
        { threshold: 0.15 }
      );
      visibility.observe(heroDevice);
    }
  }

  /* ---------- 连接方式 ---------- */
  const connectTabs = $$(".connect-tab");
  const connectStage = $("#connectStage");
  if (connectTabs.length && connectStage) {
    const descriptions = $$("[data-mode-desc]", connectStage.parentElement);
    const fallbackSteps = $$(".fallback li");
    const tabIndicator = $(".connect-indicator");

    const setMode = (mode, focusTab) => {
      let currentTab = null;
      connectTabs.forEach((tab) => {
        const selected = tab.dataset.mode === mode;
        tab.setAttribute("aria-selected", String(selected));
        tab.tabIndex = selected ? 0 : -1;
        if (selected) {
          currentTab = tab;
          if (focusTab) tab.focus();
        }
      });
      if (!currentTab) return;

      connectStage.setAttribute("data-mode", mode);
      connectStage.setAttribute("aria-labelledby", currentTab.id);
      descriptions.forEach((item) => { item.hidden = item.dataset.modeDesc !== mode; });
      fallbackSteps.forEach((item) => item.classList.toggle("on", item.dataset.step === mode));

      if (tabIndicator) {
        tabIndicator.style.width = `${currentTab.offsetWidth}px`;
        tabIndicator.style.transform = `translateX(${currentTab.offsetLeft}px)`;
        tabIndicator.classList.add("show");
      }
    };

    // 按节点实际位置重绘连线（无 JS 时退回到等比拉伸的默认路径）
    const linksSvg = $(".stage-links", connectStage);
    const layoutLinks = () => {
      if (!linksSvg) return;
      const width = connectStage.clientWidth;
      const height = connectStage.clientHeight;
      if (!width || !height) return;
      linksSvg.setAttribute("viewBox", `0 0 ${width} ${height}`);
      const center = (selector) => {
        const node = $(selector, connectStage);
        // 节点自身带 translate(-50%, -50%)，布局位置即其视觉中心
        return node ? { x: node.offsetLeft, y: node.offsetTop, r: node.offsetWidth / 2 } : null;
      };
      const phone = center(".node-phone");
      const unit = center(".node-unit");
      const hotspot = center(".node-hotspot");
      if (!phone || !unit || !hotspot) return;
      const gap = phone.r + 2;
      const straight = `M${phone.x + gap} ${phone.y} L${unit.x - gap} ${unit.y}`;
      const setPath = (selector, d) => {
        const path = $(selector, linksSvg);
        if (path) path.setAttribute("d", d);
      };
      setPath(".link-direct", straight);
      setPath(".link-unit", straight);
      setPath(".link-usb", straight);
      setPath(".link-own", `M${phone.x} ${phone.y - gap} L${hotspot.x} ${hotspot.y + gap} M${unit.x} ${unit.y - gap} L${hotspot.x} ${hotspot.y + gap}`);
    };

    connectTabs.forEach((tab, index) => {
      tab.addEventListener("click", () => setMode(tab.dataset.mode, false));
      tab.addEventListener("keydown", (event) => {
        const keys = { ArrowRight: 1, ArrowDown: 1, ArrowLeft: -1, ArrowUp: -1 };
        if (event.key in keys) {
          event.preventDefault();
          setMode(connectTabs[(index + keys[event.key] + connectTabs.length) % connectTabs.length].dataset.mode, true);
        } else if (event.key === "Home") {
          event.preventDefault();
          setMode(connectTabs[0].dataset.mode, true);
        } else if (event.key === "End") {
          event.preventDefault();
          setMode(connectTabs[connectTabs.length - 1].dataset.mode, true);
        }
      });
    });

    const relayout = () => {
      layoutLinks();
      const active = connectTabs.find((tab) => tab.getAttribute("aria-selected") === "true");
      if (active && tabIndicator) {
        tabIndicator.style.width = `${active.offsetWidth}px`;
        tabIndicator.style.transform = `translateX(${active.offsetLeft}px)`;
      }
    };
    if ("ResizeObserver" in window) new ResizeObserver(relayout).observe(connectStage);
    window.addEventListener("resize", relayout, { passive: true });
    setMode("direct", false);
    layoutLinks();
  }

  /* ---------- 协议与架构 ---------- */
  const archDiagram = $("#archDiagram");
  const protoItems = $$(".proto-item");
  if (archDiagram && protoItems.length) {
    const highlight = (item) => {
      if (item) archDiagram.setAttribute("data-active", item.dataset.proto);
    };
    const activate = (item) => {
      protoItems.forEach((el) => {
        const on = el === item;
        const trigger = $(".proto-trigger", el);
        const panel = $(".proto-more", el);
        el.classList.toggle("is-active", on);
        if (trigger) trigger.setAttribute("aria-expanded", String(on));
        if (panel) panel.setAttribute("aria-hidden", String(!on));
      });
      highlight(item);
    };
    protoItems.forEach((item) => {
      item.addEventListener("click", () => activate(item));
      item.addEventListener("focusin", () => activate(item));
      // 悬停只高亮示意图，不改变展开项，避免布局抖动
      item.addEventListener("pointerenter", () => highlight(item));
    });
    const protoList = $(".proto-list");
    if (protoList) {
      protoList.addEventListener("pointerleave", () => highlight($(".proto-item.is-active", protoList)));
    }
    activate(protoItems.find((item) => item.classList.contains("is-active")) || protoItems[0]);
  }

  /* ---------- 复制构建命令 ---------- */
  $$(".copy-btn").forEach((button) => {
    const label = $("span", button);
    const idleLabel = label ? label.textContent : "";
    let resetTimer = 0;

    const flash = (ok) => {
      if (label) label.textContent = ok ? "已复制" : "复制失败";
      button.classList.toggle("is-done", ok);
      window.clearTimeout(resetTimer);
      resetTimer = window.setTimeout(() => {
        if (label) label.textContent = idleLabel;
        button.classList.remove("is-done");
      }, 1800);
    };

    button.addEventListener("click", async () => {
      const text = button.dataset.copy || "";
      try {
        await navigator.clipboard.writeText(text);
        flash(true);
      } catch (_) {
        // 非安全上下文等场景下的兜底
        try {
          const area = document.createElement("textarea");
          area.value = text;
          area.setAttribute("readonly", "");
          area.style.position = "fixed";
          area.style.opacity = "0";
          document.body.appendChild(area);
          area.select();
          const ok = document.execCommand("copy");
          area.remove();
          flash(ok);
        } catch (error) {
          flash(false);
        }
      }
    });
  });

  /* ---------- 常见问题：旧浏览器同样保持单开 ---------- */
  const faqItems = $$(".faq-list details");
  faqItems.forEach((item) => {
    item.addEventListener("toggle", () => {
      if (!item.open) return;
      faqItems.forEach((other) => {
        if (other !== item && other.open) other.open = false;
      });
    });
  });

  /* ---------- 年份 ---------- */
  const year = $("#year");
  if (year) year.textContent = String(new Date().getFullYear());
})();
