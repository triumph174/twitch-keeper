/*
 * TwitchKeeper 注入脚本（完整版）
 * -------------------------------------------------
 * 与 Android 原生层的约定接口：
 * 1. 配置对象（由 MainActivity 注入）：
 *    window.__TK_CONFIG__ = {
 *      isDropsPage: boolean,      // 是否是隐藏的 Drops 背包 WebView
 *      lowQuality: boolean,       // 是否自动切 160p
 *      autoMute: boolean,         // 是否自动静音
 *      autoClaimDrops: boolean,   // 是否自动领 Drops
 *      stallTimeoutSec: number    // 视频卡死超时秒数
 *    }
 * 2. 回调桥接（window.TwitchKeeperBridge）：
 *    - reportStatus(msg: string)
 *    - requestReload(reason: string)
 *    - notifyDropClaimed(detail: string)
 */
(function () {
  'use strict';

  // 1. 防重复注入
  if (window.__TK_INJECTED__) return;
  window.__TK_INJECTED__ = true;

  // 读取并规范化原生注入配置
  const rawCfg = window.__TK_CONFIG__ || {};
  const CONFIG = {
    isDropsPage: Boolean(rawCfg.isDropsPage),
    lowQuality: rawCfg.lowQuality !== false,
    autoMute: rawCfg.autoMute !== false,
    autoClaimDrops: rawCfg.autoClaimDrops !== false,
    stallTimeoutSec:
      typeof rawCfg.stallTimeoutSec === 'number' && rawCfg.stallTimeoutSec >= 15
        ? rawCfg.stallTimeoutSec
        : 60
  };

  // 安全桥接封装
  function safeBridgeCall(method, arg) {
    try {
      const bridge = window.TwitchKeeperBridge;
      if (bridge && typeof bridge[method] === 'function') {
        bridge[method](String(arg == null ? '' : arg));
      }
    } catch (_) {}
  }

  function reportStatus(msg) {
    safeBridgeCall('reportStatus', msg);
  }

  function requestReload(reason) {
    safeBridgeCall('requestReload', reason);
  }

  function notifyDropClaimed(detail) {
    safeBridgeCall('notifyDropClaimed', detail);
  }

  function reportDropsSummary(items) {
    try {
      safeBridgeCall('reportDropsSummary', JSON.stringify(items || []));
    } catch (_) {}
  }

  // 2. 防后台暂停：伪装页面始终可见，并在捕获阶段拦截失焦/可见性事件
  function installAntiPause() {
    try {
      Object.defineProperty(document, 'hidden', {
        get: function () { return false; },
        configurable: true
      });
    } catch (_) {}

    try {
      Object.defineProperty(document, 'webkitHidden', {
        get: function () { return false; },
        configurable: true
      });
    } catch (_) {}

    try {
      Object.defineProperty(document, 'visibilityState', {
        get: function () { return 'visible'; },
        configurable: true
      });
    } catch (_) {}

    try {
      Object.defineProperty(document, 'webkitVisibilityState', {
        get: function () { return 'visible'; },
        configurable: true
      });
    } catch (_) {}

    const blockEvent = function (e) {
      try {
        if (e && typeof e.stopImmediatePropagation === 'function') {
          e.stopImmediatePropagation();
        }
      } catch (_) {}
    };

    try {
      document.addEventListener('visibilitychange', blockEvent, true);
      document.addEventListener('webkitvisibilitychange', blockEvent, true);
      window.addEventListener('visibilitychange', blockEvent, true);
      window.addEventListener('webkitvisibilitychange', blockEvent, true);
      window.addEventListener('blur', blockEvent, true);
    } catch (_) {}
  }

  // 通用 DOM 工具函数
  function isVisible(el) {
    try {
      if (!el || !el.isConnected) return false;
      const style = window.getComputedStyle(el);
      if (!style) return false;
      if (style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') {
        return false;
      }
      const rect = el.getBoundingClientRect();
      return rect.width > 0 && rect.height > 0;
    } catch (_) {
      return false;
    }
  }

  function isDisabled(el) {
    try {
      if (!el) return true;
      if (el.disabled === true) return true;
      if (el.getAttribute('disabled') !== null) return true;
      if (el.getAttribute('aria-disabled') === 'true') return true;
      return false;
    } catch (_) {
      return true;
    }
  }

  function safeClick(el) {
    try {
      if (!el || !isVisible(el) || isDisabled(el)) return false;
      el.click();
      return true;
    } catch (_) {
      return false;
    }
  }

  function getNormalizedText(el) {
    try {
      return (el && (el.innerText || el.textContent) || '').replace(/\s+/g, ' ').trim();
    } catch (_) {
      return '';
    }
  }

  // =========================================================================
  // 3. 直播间模式 (isDropsPage === false)
  // =========================================================================
  function startStreamMode() {
    const CHECK_INTERVAL_MS = 5000;
    const STATUS_REPORT_INTERVAL_MS = 30000;
    const RELOAD_COOLDOWN_MS = 30000;
    const QUALITY_RETRY_COOLDOWN_MS = 12000;
    const QUALITY_MAX_RETRIES = 6;

    let currentHref = '';
    try { currentHref = location.href; } catch (_) {}

    let lastVideoTime = -1;
    let stalledSec = 0;
    let missingVideoSec = 0;
    let lastReloadAt = 0;
    let lastStatusReportAt = 0;
    let lastMuteClickAt = 0;

    let qualityDone = false;
    let qualitySwitching = false;
    let qualityAttempts = 0;
    let lastQualityAttemptAt = 0;
    let selectedQualityLabel = '';

    function resetStateForNavigation() {
      lastVideoTime = -1;
      stalledSec = 0;
      missingVideoSec = 0;
      qualityDone = false;
      qualitySwitching = false;
      qualityAttempts = 0;
      lastQualityAttemptAt = 0;
      selectedQualityLabel = '';
    }

    function getMainVideo() {
      try {
        const videos = document.querySelectorAll('video');
        if (!videos || videos.length === 0) return null;
        let best = null;
        let bestArea = -1;
        for (let i = 0; i < videos.length; i++) {
          const v = videos[i];
          const rect = v.getBoundingClientRect();
          const area = rect.width * rect.height;
          if (area > bestArea) {
            bestArea = area;
            best = v;
          }
        }
        return best || videos[0];
      } catch (_) {
        return null;
      }
    }

    // 触发带冷却的重载请求
    function triggerReload(reason) {
      try {
        const now = Date.now();
        if (now - lastReloadAt < RELOAD_COOLDOWN_MS) return;
        lastReloadAt = now;
        stalledSec = 0;
        missingVideoSec = 0;
        reportStatus('触发刷新：' + reason);
        requestReload(reason);
      } catch (_) {}
    }

    // 自动点掉成人/内容分级提示或“继续观看”遮罩
    function dismissOverlays() {
      try {
        const directSelectors = [
          'button[data-a-target="content-classification-gate-overlay-start-watching-button"]',
          'button[data-a-target="player-overlay-mature-accept"]',
          'button[data-a-target="consent-banner-accept"]'
        ];
        for (let i = 0; i < directSelectors.length; i++) {
          const btn = document.querySelector(directSelectors[i]);
          if (safeClick(btn)) {
            reportStatus('已自动跳过内容提示遮罩');
            return true;
          }
        }

        // 在播放器或弹窗容器内按按钮文案兜底匹配
        const overlayContainers = document.querySelectorAll(
          '[data-a-target*="overlay"], [data-a-target*="gate"], [role="dialog"], .video-player__overlay'
        );
        const textPattern = /^(start watching|continue watching|accept|开始观看|继续观看|開始觀看|繼續觀看|我已满18岁|继续)$/i;
        for (let i = 0; i < overlayContainers.length; i++) {
          const buttons = overlayContainers[i].querySelectorAll('button');
          for (let j = 0; j < buttons.length; j++) {
            const btn = buttons[j];
            if (!isVisible(btn) || isDisabled(btn)) continue;
            const txt = getNormalizedText(btn);
            if (textPattern.test(txt)) {
              if (safeClick(btn)) {
                reportStatus('已自动点击：' + txt);
                return true;
              }
            }
          }
        }
      } catch (_) {}
      return false;
    }

    // 查找播放器静音按钮
    function findMuteButton() {
      try {
        const byTarget = document.querySelector('button[data-a-target="player-mute-unmute-button"]');
        if (byTarget && isVisible(byTarget)) return byTarget;

        const buttons = document.querySelectorAll('button[aria-label]');
        for (let i = 0; i < buttons.length; i++) {
          const btn = buttons[i];
          if (!isVisible(btn)) continue;
          const label = (btn.getAttribute('aria-label') || '').trim();
          if (/(^|\b)(mute|unmute)(\b|$)|静音|取消静音|靜音|取消靜音/i.test(label)) {
            return btn;
          }
        }
      } catch (_) {}
      return null;
    }

    // 判断静音按钮当前是否显示为“未静音（点击后将静音）”状态
    function isButtonUnmutedState(btn) {
      try {
        const label = (btn.getAttribute('aria-label') || '').trim();
        if (!label) return false;
        // 若已显示“取消静音/Unmute”，说明当前已经处于静音状态
        if (/unmute|取消静音|取消靜音|开启声音|開啟聲音/i.test(label)) {
          return false;
        }
        return /mute|静音|靜音/i.test(label);
      } catch (_) {
        return false;
      }
    }

    // 自动静音：优先点击播放器自带静音按钮，未静音时才点
    function ensureMuted(video) {
      if (!CONFIG.autoMute) return;
      try {
        const now = Date.now();
        if (now - lastMuteClickAt < 4000) return;

        const alreadyMutedByVideo = Boolean(video && (video.muted || video.volume === 0));
        if (alreadyMutedByVideo) return;

        const muteBtn = findMuteButton();
        if (muteBtn && isButtonUnmutedState(muteBtn)) {
          if (safeClick(muteBtn)) {
            lastMuteClickAt = now;
            reportStatus('已自动静音播放器');
            return;
          }
        }

        // 若按钮暂不可用或未生效，兜底直接静音 video 元素
        if (video && !video.muted) {
          video.muted = true;
          lastMuteClickAt = now;
        }
      } catch (_) {}
    }

    // 查找播放器设置按钮
    function findSettingsButton() {
      try {
        const byTarget = document.querySelector('button[data-a-target="player-settings-button"]');
        if (byTarget && isVisible(byTarget)) return byTarget;

        const buttons = document.querySelectorAll('button[aria-label]');
        for (let i = 0; i < buttons.length; i++) {
          const btn = buttons[i];
          if (!isVisible(btn)) continue;
          const label = (btn.getAttribute('aria-label') || '').trim();
          if (/^settings$|^设置$|^設定$|播放器设置/i.test(label)) {
            return btn;
          }
        }
      } catch (_) {}
      return null;
    }

    // 关闭播放器设置菜单
    function closeSettingsMenu() {
      try {
        const menu = document.querySelector('[data-a-target="player-settings-menu"]');
        if (menu && isVisible(menu)) {
          const settingsBtn = findSettingsButton();
          if (!safeClick(settingsBtn)) {
            document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
          }
        }
      } catch (_) {}
    }

    // 自动切换最低画质（优先 160p）
    function trySwitchLowestQuality(video) {
      if (!CONFIG.lowQuality || qualityDone || qualitySwitching) return;
      if (qualityAttempts >= QUALITY_MAX_RETRIES) return;

      const now = Date.now();
      if (now - lastQualityAttemptAt < QUALITY_RETRY_COOLDOWN_MS) return;

      try {
        // 若视频本身已在 160p 左右分辨率，直接标记完成
        if (video && video.videoHeight > 0 && video.videoHeight <= 180) {
          qualityDone = true;
          selectedQualityLabel = video.videoHeight + 'p';
          return;
        }

        const settingsBtn = findSettingsButton();
        if (!settingsBtn) return;

        qualitySwitching = true;
        qualityAttempts += 1;
        lastQualityAttemptAt = now;

        // 第一步：打开设置菜单
        const existingMenu = document.querySelector('[data-a-target="player-settings-menu"]');
        if (!existingMenu || !isVisible(existingMenu)) {
          safeClick(settingsBtn);
        }

        // 第二步：点击“画质 / Quality”入口
        setTimeout(function () {
          try {
            let qualityItem = document.querySelector('button[data-a-target="player-settings-menu-item-quality"]');
            if (!qualityItem || !isVisible(qualityItem)) {
              const menu = document.querySelector('[data-a-target="player-settings-menu"]') || document;
              const candidates = menu.querySelectorAll('button, [role="menuitem"]');
              for (let i = 0; i < candidates.length; i++) {
                const el = candidates[i];
                if (!isVisible(el)) continue;
                const txt = getNormalizedText(el);
                if (/quality|画质|畫質/i.test(txt)) {
                  qualityItem = el;
                  break;
                }
              }
            }

            if (!qualityItem || !safeClick(qualityItem)) {
              closeSettingsMenu();
              qualitySwitching = false;
              return;
            }

            // 第三步：选择 160p 或分辨率最低项
            setTimeout(function () {
              try {
                const menuRoot = document.querySelector('[data-a-target="player-settings-menu"]') || document;
                let optionNodes = menuRoot.querySelectorAll('[data-a-target="player-settings-submenu-quality-option"]');
                if (!optionNodes || optionNodes.length === 0) {
                  optionNodes = menuRoot.querySelectorAll('label, [role="menuitemradio"], button');
                }

                let lowestOption = null;
                let lowestRes = Infinity;
                let lowestLabel = '';

                for (let i = 0; i < optionNodes.length; i++) {
                  const node = optionNodes[i];
                  if (!isVisible(node)) continue;
                  const txt = getNormalizedText(node);
                  if (!txt || /auto|自动|自動|source/i.test(txt)) continue;

                  const match = txt.match(/(\d{3,4})p/i);
                  if (!match) continue;
                  const res = parseInt(match[1], 10);
                  if (!isNaN(res) && res < lowestRes) {
                    lowestRes = res;
                    lowestOption = node;
                    lowestLabel = res + 'p';
                  }
                }

                if (lowestOption) {
                  const radio = lowestOption.querySelector('input[type="radio"]');
                  const alreadyChecked =
                    (radio && radio.checked) ||
                    lowestOption.getAttribute('aria-checked') === 'true';

                  if (!alreadyChecked) {
                    const clickTarget = lowestOption.querySelector('label, input, button') || lowestOption;
                    try { clickTarget.click(); } catch (_) { safeClick(lowestOption); }
                  }

                  qualityDone = true;
                  selectedQualityLabel = lowestLabel;
                  reportStatus('已切换最低画质：' + lowestLabel);
                }
              } catch (_) {}

              // 第四步：关闭设置菜单
              setTimeout(function () {
                closeSettingsMenu();
                qualitySwitching = false;
              }, 300);
            }, 400);
          } catch (_) {
            closeSettingsMenu();
            qualitySwitching = false;
          }
        }, 400);
      } catch (_) {
        qualitySwitching = false;
      }
    }

    // 每 5 秒执行一次主巡检
    function tickStream() {
      try {
        // 检测 SPA 路由切换
        const href = location.href;
        if (href !== currentHref) {
          currentHref = href;
          resetStateForNavigation();
        }

        // 先尝试清理遮罩
        dismissOverlays();

        const video = getMainVideo();
        const now = Date.now();

        if (!video) {
          missingVideoSec += CHECK_INTERVAL_MS / 1000;
          if (missingVideoSec >= CONFIG.stallTimeoutSec) {
            triggerReload('长时间未检测到视频播放器');
          } else if (now - lastStatusReportAt >= STATUS_REPORT_INTERVAL_MS) {
            lastStatusReportAt = now;
            reportStatus('等待播放器加载中...');
          }
          return;
        }

        missingVideoSec = 0;

        // 播放器报错检测
        if (video.error) {
          triggerReload('视频播放错误(code=' + (video.error.code || 'unknown') + ')');
          return;
        }

        // 静音与低画质维护
        ensureMuted(video);
        trySwitchLowestQuality(video);

        // 卡死/暂停检测
        const currentTime = Number(video.currentTime || 0);
        if (lastVideoTime >= 0 && currentTime <= lastVideoTime + 0.05) {
          stalledSec += CHECK_INTERVAL_MS / 1000;

          // 若只是暂停状态，先尝试恢复播放
          if (video.paused) {
            try {
              const playPromise = video.play();
              if (playPromise && typeof playPromise.catch === 'function') {
                playPromise.catch(function () {});
              }
            } catch (_) {}
            try {
              const playBtn = document.querySelector('button[data-a-target="player-play-pause-button"]');
              if (playBtn && isVisible(playBtn)) {
                const label = (playBtn.getAttribute('aria-label') || '').trim();
                if (/^play|播放/i.test(label) && !/pause|暂停|暫停/i.test(label)) {
                  safeClick(playBtn);
                }
              }
            } catch (_) {}
          }

          if (stalledSec >= CONFIG.stallTimeoutSec) {
            triggerReload('画面连续 ' + CONFIG.stallTimeoutSec + ' 秒未前进');
            return;
          }
        } else {
          lastVideoTime = currentTime;
          stalledSec = 0;
        }

        // 定期汇报简洁中文状态
        if (now - lastStatusReportAt >= STATUS_REPORT_INTERVAL_MS) {
          lastStatusReportAt = now;
          const resText = selectedQualityLabel || (video.videoHeight > 0 ? video.videoHeight + 'p' : '画质未知');
          const muteText = video.muted || video.volume === 0 ? '已静音' : '未静音';
          const playText = stalledSec > 0 ? ('缓冲/停滞 ' + Math.round(stalledSec) + 's') : '播放正常';
          reportStatus('直播挂机中 | ' + resText + ' | ' + muteText + ' | ' + playText);
        }
      } catch (_) {}
    }

    reportStatus('直播间守护脚本已启动');
    setTimeout(tickStream, 2000);
    setInterval(tickStream, CHECK_INTERVAL_MS);
  }

  // =========================================================================
  // 4. Drops 背包页模式 (isDropsPage === true)
  // =========================================================================
  function startDropsMode() {
    if (!CONFIG.autoClaimDrops) {
      reportStatus('Drops 自动领取已关闭');
      return;
    }

    const SCAN_DURATION_MS = 60000;
    const SCAN_INTERVAL_MS = 5000;
    const CLICK_GAP_MS = 1500;

    const startTime = Date.now();
    const clickedSet = new WeakSet();
    let totalClaimed = 0;
    let isClickingQueue = false;
    let finished = false;
    let scanTimer = null;

    // 判断是否为可领取按钮
    function isClaimButton(btn) {
      try {
        if (!btn || clickedSet.has(btn) || !isVisible(btn) || isDisabled(btn)) return false;
        const txt = getNormalizedText(btn);
        if (!txt) return false;
        return /^(claim now|claim|立即领取|领取|立即領取|領取)$/i.test(txt);
      } catch (_) {
        return false;
      }
    }

    // 尝试从按钮周边卡片提取奖励名称
    function extractDropName(btn) {
      try {
        const btnText = getNormalizedText(btn);
        let container = btn.parentElement;
        for (let depth = 0; depth < 5 && container; depth++) {
          const textNodes = container.querySelectorAll('h1, h2, h3, h4, p, span');
          for (let i = 0; i < textNodes.length; i++) {
            const node = textNodes[i];
            if (btn.contains(node)) continue;
            const t = getNormalizedText(node);
            if (
              t &&
              t !== btnText &&
              t.length >= 2 &&
              t.length <= 80 &&
              !/^(claim now|claim|立即领取|领取|立即領取|領取|\d+%)$/i.test(t)
            ) {
              return t;
            }
          }
          container = container.parentElement;
        }
        return btnText || 'Twitch Drop 奖励';
      } catch (_) {
        return 'Twitch Drop 奖励';
      }
    }

    // 依次点击发现的领取按钮（间隔 1.5 秒）
    function clickButtonsSequentially(buttons, index, onDone) {
      if (index >= buttons.length) {
        onDone();
        return;
      }
      try {
        const btn = buttons[index];
        if (isClaimButton(btn)) {
          const rewardName = extractDropName(btn);
          clickedSet.add(btn);
          if (safeClick(btn)) {
            totalClaimed += 1;
            notifyDropClaimed(rewardName);
          }
        }
      } catch (_) {}

      setTimeout(function () {
        clickButtonsSequentially(buttons, index + 1, onDone);
      }, CLICK_GAP_MS);
    }

    function collectDropsSummary() {
      const results = [];
      const seen = new Set();
      try {
        // 优先查找包含百分比或领取按钮的 Drops 卡片
        const candidates = document.querySelectorAll(
          '[data-test-selector="awarded-drop__drop-name"], [data-a-target*="drop"], .tw-progress-bar, button, [role="progressbar"]'
        );
        for (let i = 0; i < candidates.length; i++) {
          const el = candidates[i];
          if (!el || !isVisible(el)) continue;

          // 向上回溯 3~5 层找卡片容器
          let card = el;
          for (let d = 0; d < 4 && card.parentElement; d++) {
            const txt = getNormalizedText(card);
            if (txt.length >= 6 && txt.length <= 260 && (/%|claim|领取|領取|progress|进度|進度/i.test(txt))) {
              break;
            }
            card = card.parentElement;
          }

          const cardText = getNormalizedText(card);
          if (!cardText || cardText.length < 4 || cardText.length > 300) continue;

          const pctMatch = cardText.match(/(\d{1,3})\s*%/);
          const hasClaimBtn = /(claim now|claim|立即领取|领取|立即領取|領取)/i.test(cardText);
          const isClaimed = /(claimed|已领取|已領取)/i.test(cardText) && !hasClaimBtn;
          if (!pctMatch && !hasClaimBtn && !isClaimed) continue;

          // 抽取标题
          let name = '';
          const titleNodes = card.querySelectorAll('h1, h2, h3, h4, p, span');
          for (let j = 0; j < titleNodes.length; j++) {
            const t = getNormalizedText(titleNodes[j]);
            if (
              t &&
              t.length >= 2 &&
              t.length <= 60 &&
              !/^(claim now|claim|立即领取|领取|立即領取|領取|claimed|已领取|\d+\s*%|of\s+\d+|剩余.*|progress)$/i.test(t)
            ) {
              name = t;
              break;
            }
          }
          if (!name) continue;

          const progress = pctMatch ? (pctMatch[1] + '%') : (hasClaimBtn ? '100%' : '');
          const status = hasClaimBtn ? '可领取' : (isClaimed ? '已领取' : '进行中');
          const key = name + '|' + progress + '|' + status;
          if (seen.has(key)) continue;
          seen.add(key);

          results.push({ name: name, progress: progress, status: status });
          if (results.length >= 20) break;
        }
      } catch (_) {}
      return results;
    }

    function finishDropsScan() {
      if (finished) return;
      finished = true;
      try {
        if (scanTimer) clearInterval(scanTimer);
      } catch (_) {}

      reportDropsSummary(collectDropsSummary());
      if (totalClaimed === 0) {
        reportStatus('Drops 检查完成：暂无可领奖励');
      } else {
        reportStatus('Drops 检查完成：本次共领取 ' + totalClaimed + ' 个奖励');
      }
    }

    function scanDropsOnce() {
      if (finished || isClickingQueue) return;

      const elapsed = Date.now() - startTime;
      try {
        reportDropsSummary(collectDropsSummary());

        const allButtons = document.querySelectorAll('button');
        const claimable = [];
        for (let i = 0; i < allButtons.length; i++) {
          if (isClaimButton(allButtons[i])) {
            claimable.push(allButtons[i]);
          }
        }

        if (claimable.length > 0) {
          isClickingQueue = true;
          clickButtonsSequentially(claimable, 0, function () {
            isClickingQueue = false;
            if (Date.now() - startTime >= SCAN_DURATION_MS) {
              finishDropsScan();
            }
          });
          return;
        }
      } catch (_) {}

      if (elapsed >= SCAN_DURATION_MS) {
        finishDropsScan();
      }
    }

    reportStatus('开始扫描 Drops 背包可领奖励...');
    setTimeout(scanDropsOnce, 1500);
    scanTimer = setInterval(scanDropsOnce, SCAN_INTERVAL_MS);
  }

  // 启动入口
  installAntiPause();
  if (CONFIG.isDropsPage) {
    startDropsMode();
  } else {
    startStreamMode();
  }
})();
