const TOKEN_KEY = 'smartbank_session_token';

const state = {
  token: localStorage.getItem(TOKEN_KEY) || '',
  user: null,
  accounts: [],
  analytics: null,
  transactions: [],
  beneficiaries: [],
  goals: [],
  fraudOverview: null,
  activeView: 'overview',
  quickOp: 'deposit',
  fraudFilter: 'ALL',
  showAccountNumber: false,
  selectedAccount: '',
  jointDashboard: null
};

// -----------------------------------------------------------------
// Helpers
// -----------------------------------------------------------------

function escapeHtml(value) {
  if (value === null || value === undefined) return '';
  return String(value)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function formatINR(num) {
  const n = Number(num || 0);
  return '₹' + n.toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

function toast(message, type = 'success') {
  const container = document.getElementById('toast-container');
  const el = document.createElement('div');
  el.className = `toast ${type}`;
  el.textContent = message;
  container.appendChild(el);
  setTimeout(() => {
    el.remove();
  }, 4200);
}

async function api(path, options = {}) {
  const headers = Object.assign({ 'Content-Type': 'application/json' }, options.headers || {});
  if (state.token) {
    headers['Authorization'] = `Bearer ${state.token}`;
  }
  const res = await fetch(path, Object.assign({}, options, { headers }));
  if (res.status === 401 && state.token) {
    clearSession();
    throw new Error('Session expired. Please sign in again.');
  }
  const text = await res.text();
  let data = {};
  try {
    data = text ? JSON.parse(text) : {};
  } catch {
    data = { message: text };
  }
  if (!res.ok) {
    throw new Error(data.error || data.message || `Request failed (${res.status})`);
  }
  return data;
}

function setSession(token, user) {
  state.token = token;
  state.user = user;
  localStorage.setItem(TOKEN_KEY, token);
}

function clearSession() {
  state.token = '';
  state.user = null;
  localStorage.removeItem(TOKEN_KEY);
  document.getElementById('app-shell').classList.add('hidden');
  document.getElementById('auth-screen').classList.remove('hidden');
}

// -----------------------------------------------------------------
// Modal
// -----------------------------------------------------------------

function openModal(title, html) {
  document.getElementById('modal-title').textContent = title;
  document.getElementById('modal-body').innerHTML = html;
  document.getElementById('modal-backdrop').classList.remove('hidden');
}

function closeModal() {
  document.getElementById('modal-backdrop').classList.add('hidden');
  document.getElementById('modal-body').innerHTML = '';
}

// -----------------------------------------------------------------
// Auth Flow
// -----------------------------------------------------------------

async function checkHealth() {
  const pill = document.getElementById('auth-db-pill');
  const topPill = document.getElementById('health-indicator');
  try {
    const h = await api('/api/health');
    pill.textContent = `● MySQL Ready (${h.schema})`;
    pill.classList.remove('error');
    if (topPill) {
      topPill.textContent = '● MySQL Connected';
      topPill.classList.remove('down');
    }
  } catch (err) {
    pill.textContent = `● Database offline: ${err.message}`;
    pill.classList.add('error');
    if (topPill) {
      topPill.textContent = '● DB Disconnected';
      topPill.classList.add('down');
    }
  }
}

function updatePasswordRulesUI(val) {
  const rules = {
    len: val.length >= 8,
    upper: /[A-Z]/.test(val),
    lower: /[a-z]/.test(val),
    digit: /[0-9]/.test(val),
    special: /[^A-Za-z0-9]/.test(val)
  };
  document.querySelectorAll('#password-rules span').forEach(span => {
    span.classList.toggle('met', Boolean(rules[span.dataset.rule]));
  });
}

async function enterDashboard() {
  try {
    const me = await api('/api/auth/me');
    state.user = me.user;
    state.accounts = me.accounts || [];
    state.analytics = me.analytics;
    if (!state.selectedAccount && state.accounts.length > 0) {
      state.selectedAccount = state.accounts[0].accountNumber;
    }

    document.getElementById('auth-screen').classList.add('hidden');
    document.getElementById('app-shell').classList.remove('hidden');

    renderSidebarUser();
    await loadAllData();
    switchView(state.activeView || 'overview');
  } catch (err) {
    clearSession();
    toast(err.message, 'error');
  }
}

async function loadAllData() {
  const [me, txRes, benRes, goalRes, fraudRes] = await Promise.all([
    api('/api/auth/me'),
    api('/api/transactions?limit=150'),
    api('/api/beneficiaries'),
    api('/api/goals'),
    api('/api/fraud/overview')
  ]);
  state.user = me.user;
  state.accounts = me.accounts || [];
  state.analytics = me.analytics;
  state.transactions = txRes.transactions || [];
  state.beneficiaries = benRes.beneficiaries || [];
  state.goals = goalRes.goals || [];
  state.fraudOverview = fraudRes;

  if (!state.accounts.some(a => a.accountNumber === state.selectedAccount) && state.accounts.length > 0) {
    state.selectedAccount = state.accounts[0].accountNumber;
  }

  renderAll();
}

function renderSidebarUser() {
  if (!state.user) return;
  document.getElementById('sidebar-name').textContent = state.user.fullName;
  document.getElementById('sidebar-role').textContent = state.user.role;
  document.getElementById('sidebar-avatar').textContent = (state.user.fullName || 'U')[0].toUpperCase();

  document.getElementById('prof-name').value = state.user.fullName || '';
  document.getElementById('prof-email').value = state.user.email || '';
  document.getElementById('prof-phone').value = state.user.phone || '';
}

function renderAll() {
  renderSidebarUser();
  populateAccountSelects();
  renderOverview();
  renderAccountsView();
  renderTransactionsTable();
  renderGoalsAndBeneficiaries();
  renderFraudView();
}

function populateAccountSelects() {
  const optionsHtml = state.accounts.map(a =>
    `<option value="${escapeHtml(a.accountNumber)}">${escapeHtml(a.accountType)} (${escapeHtml(a.maskedNumber)}) — ${escapeHtml(formatINR(a.balance))}</option>`
  ).join('');

  const overviewSel = document.getElementById('overview-account-select');
  const quickSel = document.getElementById('quick-account');
  const trfFromSel = document.getElementById('trf-from');
  const txFilterSel = document.getElementById('tx-account-filter');

  overviewSel.innerHTML = optionsHtml;
  quickSel.innerHTML = optionsHtml;
  trfFromSel.innerHTML = optionsHtml;

  if (state.selectedAccount) {
    overviewSel.value = state.selectedAccount;
    quickSel.value = state.selectedAccount;
    trfFromSel.value = state.selectedAccount;
  }

  const prevFilter = txFilterSel.value || 'ALL';
  txFilterSel.innerHTML = `<option value="ALL">All Accounts</option>` + optionsHtml;
  txFilterSel.value = prevFilter;
}

// -----------------------------------------------------------------
// Overview & Chart
// -----------------------------------------------------------------

function renderOverview() {
  const a = state.analytics || {};
  document.getElementById('kpi-balance').textContent = formatINR(a.totalBalance);
  document.getElementById('kpi-accounts-sub').textContent = `Across ${a.accountCount || 0} account${a.accountCount === 1 ? '' : 's'} (+${formatINR(a.totalSavedInGoals)} in goals)`;
  document.getElementById('kpi-credited').textContent = formatINR(a.totalCredited);
  document.getElementById('kpi-debited').textContent = formatINR(a.totalDebited);

  const openAlerts = a.openFraudAlerts || 0;
  const alertsEl = document.getElementById('kpi-alerts');
  alertsEl.textContent = openAlerts;
  alertsEl.className = `kpi-value mono ${openAlerts > 0 ? 'negative' : 'positive'}`;
  document.getElementById('kpi-alerts-sub').textContent = openAlerts > 0 ? 'Click to review flagged items' : 'All transactions clear';

  const badge = document.getElementById('nav-fraud-badge');
  const totalOpen = state.fraudOverview?.summary?.flaggedCount || 0;
  if (totalOpen > 0) {
    badge.textContent = totalOpen;
    badge.classList.remove('hidden');
  } else {
    badge.classList.add('hidden');
  }

  // Virtual Card
  const activeAcc = state.accounts.find(acc => acc.accountNumber === state.selectedAccount) || state.accounts[0];
  if (activeAcc) {
    document.getElementById('vc-type').textContent = activeAcc.accountType;
    const statusPill = document.getElementById('vc-status');
    statusPill.textContent = activeAcc.status;
    statusPill.className = `status-pill ${activeAcc.status.toLowerCase()}`;
    document.getElementById('vc-balance').textContent = formatINR(activeAcc.balance);
    document.getElementById('vc-number').textContent = state.showAccountNumber ? activeAcc.accountNumber : activeAcc.maskedNumber;
    document.getElementById('vc-rate').textContent = `${Number(activeAcc.interestRate || 0).toFixed(2)}% p.a.`;
  }

  renderCashflowChart(a.dailyFlow || []);
  renderRecentActivity();
}

function renderCashflowChart(days) {
  const container = document.getElementById('cashflow-chart');
  if (!days || days.length === 0) {
    container.innerHTML = '<p class="muted small">No recent cashflow data yet.</p>';
    return;
  }

  const maxVal = Math.max(100, ...days.flatMap(d => [Number(d.credits || 0), Number(d.debits || 0)]));
  const w = 560;
  const h = 190;
  const padL = 14;
  const padB = 28;
  const padT = 14;
  const usableH = h - padB - padT;
  const groupW = (w - padL * 2) / days.length;
  const barW = Math.min(20, groupW * 0.28);

  const bars = days.map((d, i) => {
    const gx = padL + i * groupW + groupW / 2;
    const cH = Math.max(3, (Number(d.credits || 0) / maxVal) * usableH);
    const dH = Math.max(3, (Number(d.debits || 0) / maxVal) * usableH);
    const cY = padT + (usableH - cH);
    const dY = padT + (usableH - dH);
    return `
      <g>
        <rect x="${gx - barW - 2}" y="${cY}" width="${barW}" height="${cH}" rx="4" fill="#059669">
          <title>${escapeHtml(d.label)} Credits: ${escapeHtml(formatINR(d.credits))}</title>
        </rect>
        <rect x="${gx + 2}" y="${dY}" width="${barW}" height="${dH}" rx="4" fill="#2563eb">
          <title>${escapeHtml(d.label)} Debits: ${escapeHtml(formatINR(d.debits))}</title>
        </rect>
        <text x="${gx}" y="${h - 8}" text-anchor="middle" fill="#64748b" font-size="11" font-family="Plus Jakarta Sans, sans-serif">${escapeHtml(d.label)}</text>
      </g>
    `;
  }).join('');

  container.innerHTML = `
    <svg viewBox="0 0 ${w} ${h}" width="100%" height="${h}" preserveAspectRatio="xMidYMid meet">
      <line x1="${padL}" y1="${padT + usableH}" x2="${w - padL}" y2="${padT + usableH}" stroke="#e2e8f0" stroke-width="1" />
      ${bars}
    </svg>
  `;
}

function renderRecentActivity() {
  const el = document.getElementById('recent-tx-list');
  const recent = state.transactions.slice(0, 5);
  if (recent.length === 0) {
    el.innerHTML = '<div class="muted small">No transactions yet. Make a deposit to get started!</div>';
    return;
  }
  el.innerHTML = recent.map(t => {
    const isDebit = t.direction === 'DEBIT';
    const sign = isDebit ? '-' : '+';
    const cls = t.status === 'FAILED' ? 'muted' : (isDebit ? 'negative' : 'positive');
    return `
      <div class="recent-item">
        <div>
          <div class="recent-title">${escapeHtml(t.transactionType.replace('_', ' '))}</div>
          <div class="recent-sub">${escapeHtml(t.description || t.transactionId)} • ${escapeHtml(t.dateTime)}</div>
        </div>
        <div class="recent-amt mono ${cls}">
          ${sign}${escapeHtml(formatINR(t.amount))}
          <div class="recent-sub">${escapeHtml(t.status)}</div>
        </div>
      </div>
    `;
  }).join('');
}

// -----------------------------------------------------------------
// Accounts & Transfers
// -----------------------------------------------------------------

function renderAccountsView() {
  const grid = document.getElementById('accounts-grid');
  grid.innerHTML = state.accounts.map(a => {
    const isFrozen = a.status === 'FROZEN';
    return `
      <div class="account-tile">
        <div class="account-tile-top">
          <strong>${escapeHtml(a.accountType)} Account</strong>
          <span class="status-pill ${escapeHtml(a.status.toLowerCase())}">${escapeHtml(a.status)}</span>
        </div>
        <div class="account-tile-bal mono">${escapeHtml(formatINR(a.balance))}</div>
        <div class="small muted mono">No: ${escapeHtml(a.accountNumber)}</div>
        <div class="small muted">Interest: ${Number(a.interestRate || 0).toFixed(2)}% p.a. • Opened ${escapeHtml((a.createdAt || '').slice(0, 10))}</div>
        <div class="account-tile-actions">
          <button class="btn btn-outline btn-xs" type="button" onclick="toggleAccountFreeze('${escapeHtml(a.accountNumber)}', '${isFrozen ? 'ACTIVE' : 'FROZEN'}')">
            ${isFrozen ? '🔓 Unfreeze' : '❄️ Freeze'}
          </button>
          <button class="btn btn-ghost btn-xs" type="button" onclick="copyText('${escapeHtml(a.accountNumber)}')">Copy #</button>
        </div>
      </div>
    `;
  }).join('');

  const chipsEl = document.getElementById('trf-beneficiary-chips');
  if (state.beneficiaries.length === 0) {
    chipsEl.innerHTML = '<span class="muted small">No saved beneficiaries yet. Add them in Goals &amp; Payees.</span>';
  } else {
    chipsEl.innerHTML = state.beneficiaries.map(b =>
      `<button type="button" class="chip" onclick="pickBeneficiary('${escapeHtml(b.accountNumber)}', '${escapeHtml(b.nickname)}')">
        ${escapeHtml(b.nickname)} (${escapeHtml(b.accountNumber)})
      </button>`
    ).join('');
  }
}

window.toggleAccountFreeze = async function(accountNumber, newStatus) {
  try {
    await api('/api/accounts/status', {
      method: 'POST',
      body: JSON.stringify({ accountNumber, status: newStatus })
    });
    toast(`Account ${accountNumber} is now ${newStatus}.`);
    await loadAllData();
  } catch (err) {
    toast(err.message, 'error');
  }
};

window.copyText = function(text) {
  navigator.clipboard?.writeText(text);
  toast(`Copied ${text}`);
};

window.pickBeneficiary = function(accountNumber, nickname) {
  document.getElementById('trf-to').value = accountNumber;
  verifyRecipient('trf-to', 'trf-lookup-result');
  toast(`Selected ${nickname}`);
};

async function verifyRecipient(inputId, hintId) {
  const acc = document.getElementById(inputId).value.trim();
  const hint = document.getElementById(hintId);
  if (!acc) {
    hint.classList.add('hidden');
    return;
  }
  try {
    const info = await api(`/api/accounts/lookup?accountNumber=${encodeURIComponent(acc)}`);
    hint.textContent = `✓ Verified: ${info.accountHolderName} (${info.accountType}, ${info.status})`;
    hint.className = 'lookup-hint';
    hint.classList.remove('hidden');
  } catch (err) {
    hint.textContent = `✕ ${err.message}`;
    hint.className = 'lookup-hint error';
    hint.classList.remove('hidden');
  }
}

function showTransactionReceipt(res) {
  const alertHtml = res.fraudAlert ? `
    <div class="form-error">
      <strong>⚠️ Fraud Shield Alert (${escapeHtml(res.fraudAlert.alertId)})</strong><br/>
      Risk Score: ${escapeHtml(res.fraudAlert.riskScore)}/100 (${escapeHtml(res.fraudAlert.riskLevel)})<br/>
      ${escapeHtml(res.fraudAlert.reasonSummary)}
    </div>
  ` : '';

  openModal('Transaction Confirmed', `
    <div class="receipt-box">
      <div class="receipt-row"><span>Transaction ID</span><strong class="mono">${escapeHtml(res.transactionId)}</strong></div>
      <div class="receipt-row"><span>Type</span><strong>${escapeHtml(res.type)}</strong></div>
      <div class="receipt-row"><span>Account</span><strong class="mono">${escapeHtml(res.accountNumber)}</strong></div>
      ${res.recipientAccount ? `<div class="receipt-row"><span>Recipient</span><strong class="mono">${escapeHtml(res.recipientAccount)}</strong></div>` : ''}
      <div class="receipt-row"><span>Amount</span><strong class="mono">${escapeHtml(formatINR(res.amount))}</strong></div>
      <div class="receipt-row"><span>Previous Balance</span><span class="mono">${escapeHtml(formatINR(res.previousBalance))}</span></div>
      <div class="receipt-row"><span>New Balance</span><strong class="mono positive">${escapeHtml(formatINR(res.newBalance))}</strong></div>
      <div class="receipt-row"><span>Timestamp</span><span>${escapeHtml(res.timestamp)}</span></div>
    </div>
    ${alertHtml}
    <button class="btn btn-primary" type="button" onclick="closeModal()">Done</button>
  `);
}

// -----------------------------------------------------------------
// Transactions & CSV
// -----------------------------------------------------------------

async function loadFilteredTransactions() {
  const accountNumber = document.getElementById('tx-account-filter').value;
  const type = document.getElementById('tx-type-filter').value;
  const status = document.getElementById('tx-status-filter').value;
  const search = document.getElementById('tx-search').value.trim();

  const qs = new URLSearchParams({ accountNumber, type, status, search, limit: '200' });
  const data = await api(`/api/transactions?${qs.toString()}`);
  state.transactions = data.transactions || [];
  renderTransactionsTable();
}

function renderTransactionsTable() {
  const tbody = document.getElementById('tx-table-body');
  if (!state.transactions || state.transactions.length === 0) {
    tbody.innerHTML = '<tr><td colspan="7" class="muted">No matching transactions found.</td></tr>';
    return;
  }
  tbody.innerHTML = state.transactions.map(t => {
    const isDebit = t.direction === 'DEBIT';
    const sign = isDebit ? '-' : '+';
    const amtClass = t.status === 'FAILED' ? 'muted' : (isDebit ? 'negative' : 'positive');
    return `
      <tr>
        <td class="mono">${escapeHtml(t.transactionId)}</td>
        <td class="mono">${escapeHtml(t.accountNumber)}</td>
        <td>${escapeHtml(t.transactionType)}</td>
        <td class="mono ${amtClass}"><strong>${sign}${escapeHtml(formatINR(t.amount))}</strong></td>
        <td class="mono small">${escapeHtml(t.dateTime)}</td>
        <td><span class="status-pill ${escapeHtml(t.status.toLowerCase())}">${escapeHtml(t.status)}</span></td>
        <td class="small">${escapeHtml(t.description || '-')}</td>
      </tr>
    `;
  }).join('');
}

// -----------------------------------------------------------------
// Goals & Beneficiaries
// -----------------------------------------------------------------

function renderGoalsAndBeneficiaries() {
  const goalsEl = document.getElementById('goals-list');
  if (state.goals.length === 0) {
    goalsEl.innerHTML = '<div class="muted small">No savings goals yet. Create one to start setting funds aside!</div>';
  } else {
    goalsEl.innerHTML = state.goals.map(g => `
      <div class="goal-card">
        <div class="goal-top">
          <strong>${escapeHtml(g.title)}</strong>
          <span class="status-pill ${escapeHtml(g.status.toLowerCase())}">${escapeHtml(g.status)} (${g.progressPercent}%)</span>
        </div>
        <div class="small muted">Linked Account: <span class="mono">${escapeHtml(g.accountNumber)}</span></div>
        <div class="progress-track"><div class="progress-fill" style="width:${Math.min(100, g.progressPercent)}%"></div></div>
        <div class="receipt-row small">
          <strong class="mono">${escapeHtml(formatINR(g.currentAmount))}</strong>
          <span class="muted mono">Target: ${escapeHtml(formatINR(g.targetAmount))}</span>
        </div>
        <div class="goal-actions">
          <button class="btn btn-primary btn-xs" type="button" onclick="promptGoalAction(${g.goalId}, 'contribute', '${escapeHtml(g.title)}')">+ Add Funds</button>
          <button class="btn btn-outline btn-xs" type="button" onclick="promptGoalAction(${g.goalId}, 'withdraw', '${escapeHtml(g.title)}')">Withdraw</button>
          <button class="btn btn-ghost btn-xs" type="button" onclick="deleteGoal(${g.goalId})">Close &amp; Refund</button>
        </div>
      </div>
    `).join('');
  }

  const benEl = document.getElementById('beneficiaries-list');
  if (state.beneficiaries.length === 0) {
    benEl.innerHTML = '<div class="muted small">No saved beneficiaries yet. Add one for instant transfers.</div>';
  } else {
    benEl.innerHTML = state.beneficiaries.map(b => `
      <div class="payee-card">
        <div>
          <strong>${escapeHtml(b.nickname)}</strong>
          <div class="small muted">${escapeHtml(b.accountHolderName || 'SmartBank Account')} • <span class="mono">${escapeHtml(b.accountNumber)}</span></div>
        </div>
        <div style="display:flex;gap:6px;">
          <button class="btn btn-primary btn-xs" type="button" onclick="sendToBeneficiary('${escapeHtml(b.accountNumber)}', '${escapeHtml(b.nickname)}')">Send</button>
          <button class="btn btn-ghost btn-xs" type="button" onclick="deleteBeneficiary(${b.beneficiaryId})">Remove</button>
        </div>
      </div>
    `).join('');
  }
}

window.sendToBeneficiary = function(accNum, nickname) {
  switchView('accounts');
  document.getElementById('trf-to').value = accNum;
  verifyRecipient('trf-to', 'trf-lookup-result');
  toast(`Ready to transfer to ${nickname}`);
};

window.promptGoalAction = function(goalId, action, title) {
  const isContrib = action === 'contribute';
  openModal(isContrib ? `Add Funds to "${title}"` : `Withdraw from "${title}"`, `
    <form id="goal-amt-form" class="stack-form">
      <div class="form-group">
        <label for="goal-op-amount">Amount (₹)</label>
        <input id="goal-op-amount" type="number" step="0.01" min="1" required placeholder="e.g. 1000" />
      </div>
      <button type="submit" class="btn btn-primary">${isContrib ? 'Contribute' : 'Withdraw'}</button>
    </form>
  `);
  document.getElementById('goal-amt-form').onsubmit = async (e) => {
    e.preventDefault();
    const amount = Number(document.getElementById('goal-op-amount').value);
    try {
      await api(`/api/goals/${action}`, { method: 'POST', body: JSON.stringify({ goalId, amount }) });
      closeModal();
      toast(isContrib ? 'Funds moved to savings goal!' : 'Funds returned to your account!');
      await loadAllData();
    } catch (err) {
      toast(err.message, 'error');
    }
  };
};

window.deleteGoal = async function(goalId) {
  try {
    await api(`/api/goals?id=${goalId}`, { method: 'DELETE' });
    toast('Goal closed and any remaining funds refunded.');
    await loadAllData();
  } catch (err) {
    toast(err.message, 'error');
  }
};

window.deleteBeneficiary = async function(id) {
  try {
    await api(`/api/beneficiaries?id=${id}`, { method: 'DELETE' });
    toast('Beneficiary removed.');
    await loadAllData();
  } catch (err) {
    toast(err.message, 'error');
  }
};

// -----------------------------------------------------------------
// Fraud Shield View
// -----------------------------------------------------------------

function renderFraudView() {
  const f = state.fraudOverview;
  if (!f) return;
  const s = f.summary || {};

  document.getElementById('fr-monitored').textContent = s.monitoredTransactions ?? 0;
  document.getElementById('fr-flagged').textContent = s.flaggedCount ?? 0;
  document.getElementById('fr-closed').textContent = `${s.reviewedCount ?? 0} / ${s.confirmedCount ?? 0}`;
  document.getElementById('fr-amount').textContent = formatINR(s.amountUnderAlert || 0);

  // Populate rule inputs
  const rc = f.ruleConfig || {};
  if (rc.highValueLimit !== undefined) {
    document.getElementById('rule-high-val').value = rc.highValueLimit;
    document.getElementById('rule-unusual-mult').value = rc.unusualAmountMultiplier;
    document.getElementById('rule-max-tx').value = rc.maxTransactionsInWindow;
    document.getElementById('rule-freq-min').value = rc.frequencyWindowMinutes;
    document.getElementById('rule-max-repeat').value = rc.maxSameAmountInWindow;
    document.getElementById('rule-max-trf').value = rc.maxTransfersInWindow;
  }

  if (state.selectedAccount && !document.getElementById('sim-account').value) {
    document.getElementById('sim-account').value = state.selectedAccount;
  }

  const alerts = (f.alerts || []).filter(a => state.fraudFilter === 'ALL' || a.status === state.fraudFilter);
  const tbody = document.getElementById('fraud-table-body');
  if (alerts.length === 0) {
    tbody.innerHTML = '<tr><td colspan="8" class="muted">No fraud alerts match this filter.</td></tr>';
    return;
  }

  tbody.innerHTML = alerts.map(a => `
    <tr>
      <td class="mono"><strong>${escapeHtml(a.alertId)}</strong></td>
      <td class="mono small">${escapeHtml(a.transactionId)}</td>
      <td class="mono">${escapeHtml(a.accountNumber)}</td>
      <td class="mono"><strong>${escapeHtml(formatINR(a.amount))}</strong></td>
      <td><span class="status-pill ${escapeHtml(a.riskLevel.toLowerCase())}">${a.riskScore}/100 ${escapeHtml(a.riskLevel)}</span></td>
      <td class="small">${escapeHtml(a.reasonSummary)}</td>
      <td><span class="status-pill ${escapeHtml(a.status.toLowerCase())}">${escapeHtml(a.statusLabel)}</span></td>
      <td>
        <button class="btn btn-outline btn-xs" type="button" onclick="openAlertDetail('${escapeHtml(a.alertId)}')">Inspect</button>
      </td>
    </tr>
  `).join('');
}

window.openAlertDetail = function(alertId) {
  const alert = (state.fraudOverview?.alerts || []).find(a => a.alertId === alertId);
  if (!alert) return;

  const reasonsHtml = (alert.reasons || []).map(r => `<li>${escapeHtml(r)}</li>`).join('');
  const histHtml = (alert.history || []).map(h =>
    `<div class="small muted">• <strong>${escapeHtml(h.statusLabel)}</strong> by ${escapeHtml(h.changedBy)} (${escapeHtml(h.changedAt)})${h.note ? ' — ' + escapeHtml(h.note) : ''}</div>`
  ).join('');

  const reviewActions = alert.status === 'FLAGGED' ? `
    <div class="form-group">
      <label for="review-note">Analyst Note</label>
      <input id="review-note" type="text" placeholder="e.g. Verified with customer over phone" />
    </div>
    <label style="display:flex;align-items:center;gap:8px;font-size:0.85rem;">
      <input id="freeze-on-confirm" type="checkbox" checked /> Freeze account if confirming fraud
    </label>
    <div style="display:flex;gap:10px;">
      <button class="btn btn-primary" type="button" onclick="submitFraudReview('${escapeHtml(alert.alertId)}', 'MARK_REVIEWED')">Mark as Genuine</button>
      <button class="btn btn-danger" type="button" onclick="submitFraudReview('${escapeHtml(alert.alertId)}', 'CONFIRM_FRAUD')">Confirm Fraud</button>
    </div>
  ` : `<div class="small muted">This alert is already closed (${escapeHtml(alert.statusLabel)}).</div>`;

  openModal(`Fraud Alert ${alert.alertId}`, `
    <div class="receipt-box">
      <div class="receipt-row"><span>Transaction ID</span><strong class="mono">${escapeHtml(alert.transactionId)}</strong></div>
      <div class="receipt-row"><span>Account</span><strong class="mono">${escapeHtml(alert.accountNumber)}</strong></div>
      <div class="receipt-row"><span>Amount</span><strong class="mono">${escapeHtml(formatINR(alert.amount))}</strong></div>
      <div class="receipt-row"><span>Risk Score</span><strong>${alert.riskScore}/100 (${escapeHtml(alert.riskLevel)})</strong></div>
      <div class="receipt-row"><span>Status</span><span class="status-pill ${escapeHtml(alert.status.toLowerCase())}">${escapeHtml(alert.statusLabel)}</span></div>
    </div>
    <div><strong>Triggered Rules</strong><ul style="margin:6px 0 0 18px;padding:0;font-size:0.88rem;">${reasonsHtml}</ul></div>
    <div><strong>Audit History</strong><div style="display:flex;flex-direction:column;gap:4px;margin-top:4px;">${histHtml}</div></div>
    ${reviewActions}
  `);
};

window.submitFraudReview = async function(alertId, action) {
  const note = document.getElementById('review-note')?.value || '';
  const freezeAccount = Boolean(document.getElementById('freeze-on-confirm')?.checked);
  try {
    await api('/api/fraud/review', {
      method: 'POST',
      body: JSON.stringify({ alertId, action, note, freezeAccount })
    });
    closeModal();
    toast(`Alert ${alertId} updated.`);
    await loadAllData();
  } catch (err) {
    toast(err.message, 'error');
  }
};

// -----------------------------------------------------------------
// Joint Accounts
// -----------------------------------------------------------------
async function loadJointDashboard() {
  try {
    const data = await api('/api/joint-accounts');
    state.jointDashboard = data;
    renderJointDashboard();
  } catch (err) { toast(err.message, 'error'); }
}

function renderJointDashboard() {
  const data = state.jointDashboard || {accounts:[], invitations:[], pendingApprovals:[], activity:[]};
  const empty = text => `<div class="joint-empty">${escapeHtml(text)}</div>`;
  const invitations = document.getElementById('joint-invitations');
  invitations.innerHTML = (data.invitations || []).map(i => `<div class="joint-item"><strong>${escapeHtml(i.inviterName)}</strong><div class="muted small">${escapeHtml(i.inviterEmail)} invited you to account ${escapeHtml(i.accountNumber)}</div><div class="joint-meta"><span class="joint-pill">${escapeHtml(i.operatingInstruction.replaceAll('_',' '))}</span></div><div class="joint-actions"><button class="btn btn-primary btn-sm" data-invite-action="ACCEPTED" data-request-id="${i.requestId}">Accept</button><button class="btn btn-outline btn-sm" data-invite-action="REJECTED" data-request-id="${i.requestId}">Reject</button></div></div>`).join('') || empty('No pending invitations.');
  const accounts = data.accounts || [];
  document.getElementById('joint-account-list').innerHTML = accounts.map(a => `<article class="joint-account-card"><h4>${escapeHtml(a.accountType)} Joint Account</h4><div class="muted small">${escapeHtml(a.accountNumber)} · ${escapeHtml(a.status)}</div><div class="kpi-value mono">${formatINR(a.balance)}</div><div class="joint-meta"><span class="joint-pill">${escapeHtml(a.operatingInstruction.replaceAll('_',' '))}</span></div><div class="muted small">Account holders</div>${(a.holders||[]).map(h=>`<div class="joint-holder"><strong>${escapeHtml(h.fullName)}</strong> · ${escapeHtml(h.role)} · ${escapeHtml(h.status)}${h.role==='JOINT'&&h.status==='ACTIVE'&&Number(a.holders.filter(x=>x.status==='ACTIVE').length)===2&&(a.holders||[]).some(x=>x.userId===state.user.userId&&x.role==='PRIMARY'&&x.status==='ACTIVE')?` <button class="btn btn-outline btn-sm" data-remove-holder="${h.userId}" data-account-number="${escapeHtml(a.accountNumber)}" type="button">Remove holder</button>`:''}</div>`).join('')}${(a.holders||[]).filter(h=>h.status==='ACTIVE').length===1&&(a.holders||[]).some(h=>h.userId===state.user.userId&&h.role==='PRIMARY')?`<div class="joint-actions"><button class="btn btn-outline btn-sm" data-invite-holder="${escapeHtml(a.accountNumber)}" type="button">Invite replacement holder</button></div>`:''}</article>`).join('') || empty('No joint accounts yet. Create one by inviting another registered SmartBank user.');
  const select = document.getElementById('joint-tx-account');
  const old = select.value;
  select.innerHTML = `<option value="">Select joint account</option>` + accounts.map(a=>`<option value="${escapeHtml(a.accountNumber)}">${escapeHtml(a.accountNumber)} · ${escapeHtml(a.operatingInstruction.replaceAll('_',' '))}</option>`).join('');
  if (accounts.some(a=>a.accountNumber===old)) select.value=old;
  document.getElementById('joint-approvals').innerHTML = (data.pendingApprovals||[]).map(q=>`<div class="joint-item"><strong>${escapeHtml(q.type)} · ${formatINR(q.amount)}</strong><div class="muted small">${escapeHtml(q.initiatorName)} requested on ${escapeHtml(q.accountNumber)}</div><p class="small">${escapeHtml(q.description||'No description')}</p><div class="joint-actions"><button class="btn btn-primary btn-sm" data-tx-decision="APPROVED" data-request-id="${escapeHtml(q.requestId)}">Approve</button><button class="btn btn-outline btn-sm" data-tx-decision="REJECTED" data-request-id="${escapeHtml(q.requestId)}">Reject</button></div></div>`).join('') || empty('No transactions are waiting for your approval.');
  document.getElementById('joint-activity').innerHTML = (data.activity||[]).map(a=>`<div class="joint-item"><strong>${escapeHtml(a.action.replaceAll('_',' '))}</strong><div class="muted small">${escapeHtml(a.actor)} · ${escapeHtml(a.accountNumber)} · ${escapeHtml(a.createdAt)}</div><div class="small">${escapeHtml(a.details||'')}</div></div>`).join('') || empty('No joint-account activity recorded yet.');
  const badge=document.getElementById('nav-joint-badge'); const count=(data.invitations||[]).length+(data.pendingApprovals||[]).length;
  badge.textContent=count; badge.classList.toggle('hidden',count===0);
}

// -----------------------------------------------------------------
// Navigation
// -----------------------------------------------------------------

const VIEW_META = {
  overview: ['Overview', 'Real-time balances, cashflow & fraud protection'],
  accounts: ['Accounts & Payments', 'Manage bank accounts & ACID funds transfers'],
  transactions: ['Transactions', 'Filterable audit ledger & CSV statements'],
  goals: ['Goals & Payees', 'Savings pots & verified beneficiaries'],
  fraud: ['Fraud Shield', 'Persistent alert queue, rule thresholds & simulator'],
  joint: ['Joint Accounts', 'Two-holder banking, invitations and shared approvals'],
  settings: ['Profile & Security', 'Update customer profile & account password']
};

function switchView(viewName) {
  state.activeView = viewName;
  document.querySelectorAll('.nav-item').forEach(btn => {
    btn.classList.toggle('active', btn.dataset.view === viewName);
  });
  document.querySelectorAll('.view').forEach(sec => {
    sec.classList.toggle('hidden', sec.id !== `view-${viewName}`);
  });
  const [title, sub] = VIEW_META[viewName] || ['SmartBank', ''];
  document.getElementById('page-title').textContent = title;
  document.getElementById('page-subtitle').textContent = sub;
  document.getElementById('sidebar').classList.remove('open');
  if (viewName === 'joint') loadJointDashboard();
}

// -----------------------------------------------------------------
// Event Wiring
// -----------------------------------------------------------------

function initEvents() {
  // Auth Tabs
  document.getElementById('tab-login').onclick = () => {
    document.getElementById('tab-login').classList.add('active');
    document.getElementById('tab-register').classList.remove('active');
    document.getElementById('login-form').classList.remove('hidden');
    document.getElementById('register-form').classList.add('hidden');
  };
  document.getElementById('tab-register').onclick = () => {
    document.getElementById('tab-register').classList.add('active');
    document.getElementById('tab-login').classList.remove('active');
    document.getElementById('register-form').classList.remove('hidden');
    document.getElementById('login-form').classList.add('hidden');
  };

  document.getElementById('reg-pass').addEventListener('input', (e) => updatePasswordRulesUI(e.target.value));

  document.getElementById('login-form').onsubmit = async (e) => {
    e.preventDefault();
    const errEl = document.getElementById('login-error');
    errEl.classList.add('hidden');
    try {
      const res = await api('/api/auth/login', {
        method: 'POST',
        body: JSON.stringify({
          usernameOrEmail: document.getElementById('login-id').value.trim(),
          password: document.getElementById('login-pass').value
        })
      });
      setSession(res.token, res.user);
      toast(`Welcome back, ${res.user.fullName}!`);
      await enterDashboard();
    } catch (err) {
      errEl.textContent = err.message;
      errEl.classList.remove('hidden');
    }
  };

  document.getElementById('demo-login-btn').onclick = async () => {
    try {
      const res = await api('/api/auth/demo', { method: 'POST', body: '{}' });
      setSession(res.token, res.user);
      toast(`Signed in as ${res.user.fullName} (Demo)`);
      await enterDashboard();
    } catch (err) {
      toast(err.message, 'error');
    }
  };

  document.getElementById('register-form').onsubmit = async (e) => {
    e.preventDefault();
    const errEl = document.getElementById('register-error');
    errEl.classList.add('hidden');
    try {
      const res = await api('/api/auth/register', {
        method: 'POST',
        body: JSON.stringify({
          fullName: document.getElementById('reg-name').value.trim(),
          phone: document.getElementById('reg-phone').value.trim(),
          email: document.getElementById('reg-email').value.trim(),
          username: document.getElementById('reg-username').value.trim(),
          password: document.getElementById('reg-pass').value,
          confirmPassword: document.getElementById('reg-confirm').value
        })
      });
      setSession(res.token, res.user);
      toast('Account created in MySQL! Welcome to SmartBank.');
      await enterDashboard();
    } catch (err) {
      errEl.textContent = err.message;
      errEl.classList.remove('hidden');
    }
  };

  // Sidebar & Topbar
  document.querySelectorAll('.nav-item').forEach(btn => {
    btn.onclick = () => switchView(btn.dataset.view);
  });
  document.getElementById('joint-refresh-btn').onclick = loadJointDashboard;
  document.getElementById('joint-tx-type').onchange = e => document.getElementById('joint-recipient-wrap').classList.toggle('hidden', e.target.value !== 'TRANSFER');
  document.getElementById('joint-create-form').onsubmit = async e => {
    e.preventDefault();
    try {
      const result = await api('/api/joint-accounts', {method:'POST', body:JSON.stringify({
        inviteeEmail:document.getElementById('joint-invite-email').value.trim(),
        accountType:document.getElementById('joint-account-type').value,
        operatingInstruction:document.getElementById('joint-mandate').value,
        initialDeposit:Number(document.getElementById('joint-opening-deposit').value||0)
      })});
      toast(result.message); e.target.reset(); await loadJointDashboard();
    } catch(err) { toast(err.message,'error'); }
  };
  document.getElementById('joint-transaction-form').onsubmit = async e => {
    e.preventDefault();
    try {
      const result = await api('/api/joint-accounts/transactions',{method:'POST',body:JSON.stringify({
        accountNumber:document.getElementById('joint-tx-account').value,
        type:document.getElementById('joint-tx-type').value,
        recipientAccount:document.getElementById('joint-tx-recipient').value.trim(),
        amount:Number(document.getElementById('joint-tx-amount').value),
        description:document.getElementById('joint-tx-description').value.trim()
      })});
      toast(result.message); e.target.reset(); document.getElementById('joint-recipient-wrap').classList.add('hidden'); await loadJointDashboard(); await loadAllData();
    } catch(err) { toast(err.message,'error'); }
  };
  document.getElementById('joint-invitations').onclick = async e => {
    const b=e.target.closest('[data-invite-action]'); if(!b)return;
    try { const r=await api('/api/joint-accounts/invitations/respond',{method:'POST',body:JSON.stringify({requestId:Number(b.dataset.requestId),decision:b.dataset.inviteAction})}); toast(r.message); await loadJointDashboard(); await loadAllData(); }
    catch(err){toast(err.message,'error');}
  };
  document.getElementById('joint-account-list').onclick = async e => {
    const invite=e.target.closest('[data-invite-holder]');
    if(invite){const email=window.prompt('Enter the registered SmartBank email of the replacement holder:');if(!email)return;try{const r=await api('/api/joint-accounts/invitations',{method:'POST',body:JSON.stringify({accountNumber:invite.dataset.inviteHolder,inviteeEmail:email.trim()})});toast(r.message);await loadJointDashboard();}catch(err){toast(err.message,'error');}return;}
    const remove=e.target.closest('[data-remove-holder]');
    if(remove){if(!window.confirm("Remove this holder access to the joint account?"))return;try{const r=await api('/api/joint-accounts/holders/remove',{method:'POST',body:JSON.stringify({accountNumber:remove.dataset.accountNumber,holderUserId:Number(remove.dataset.removeHolder)})});toast(r.message);await loadJointDashboard();await loadAllData();}catch(err){toast(err.message,'error');}}
  };
  document.getElementById('joint-approvals').onclick = async e => {
    const b=e.target.closest('[data-tx-decision]'); if(!b)return;
    try { const r=await api('/api/joint-accounts/transactions/decision',{method:'POST',body:JSON.stringify({requestId:b.dataset.requestId,decision:b.dataset.txDecision,comments:''})}); toast(r.message); await loadJointDashboard(); await loadAllData(); }
    catch(err){toast(err.message,'error');}
  };
  document.getElementById('mobile-menu-btn').onclick = () => {
    document.getElementById('sidebar').classList.toggle('open');
  };
  document.getElementById('logout-btn').onclick = async () => {
    try { await api('/api/auth/logout', { method: 'POST', body: '{}' }); } catch {}
    clearSession();
    toast('Signed out.');
  };
  document.getElementById('refresh-all-btn').onclick = async () => {
    await loadAllData();
    toast('Synced live MySQL data.');
  };
  document.getElementById('quick-transfer-btn').onclick = () => switchView('accounts');
  document.getElementById('view-all-tx-btn').onclick = () => switchView('transactions');
  document.getElementById('kpi-fraud-card').onclick = () => switchView('fraud');

  // Overview Virtual Card
  document.getElementById('overview-account-select').onchange = (e) => {
    state.selectedAccount = e.target.value;
    document.getElementById('quick-account').value = state.selectedAccount;
    renderOverview();
  };
  document.getElementById('toggle-mask-btn').onclick = () => {
    state.showAccountNumber = !state.showAccountNumber;
    document.getElementById('toggle-mask-btn').textContent = state.showAccountNumber ? 'Hide Number' : 'Show Number';
    renderOverview();
  };

  // Quick Operation Tabs
  document.querySelectorAll('#quick-op-tabs .seg-btn').forEach(btn => {
    btn.onclick = () => {
      state.quickOp = btn.dataset.op;
      document.querySelectorAll('#quick-op-tabs .seg-btn').forEach(b => b.classList.toggle('active', b === btn));
      const isTransfer = state.quickOp === 'transfer';
      document.getElementById('quick-recipient-group').classList.toggle('hidden', !isTransfer);
      document.getElementById('quick-submit-btn').textContent =
        state.quickOp === 'deposit' ? 'Confirm Deposit' :
        state.quickOp === 'withdraw' ? 'Confirm Withdrawal' : 'Send Transfer';
    };
  });

  document.querySelectorAll('.amount-chips .chip').forEach(chip => {
    chip.onclick = () => {
      document.getElementById('quick-amount').value = chip.dataset.amt;
    };
  });

  document.getElementById('quick-lookup-btn').onclick = () => verifyRecipient('quick-recipient', 'quick-lookup-result');
  document.getElementById('trf-lookup-btn').onclick = () => verifyRecipient('trf-to', 'trf-lookup-result');

  document.getElementById('quick-op-form').onsubmit = async (e) => {
    e.preventDefault();
    const acc = document.getElementById('quick-account').value;
    const amount = Number(document.getElementById('quick-amount').value);
    const description = document.getElementById('quick-note').value.trim();

    try {
      let res;
      if (state.quickOp === 'deposit') {
        res = await api('/api/transactions/deposit', { method: 'POST', body: JSON.stringify({ accountNumber: acc, amount, description }) });
      } else if (state.quickOp === 'withdraw') {
        res = await api('/api/transactions/withdraw', { method: 'POST', body: JSON.stringify({ accountNumber: acc, amount, description }) });
      } else {
        const toAccount = document.getElementById('quick-recipient').value.trim();
        res = await api('/api/transactions/transfer', { method: 'POST', body: JSON.stringify({ fromAccount: acc, toAccount, amount, description }) });
      }
      document.getElementById('quick-amount').value = '';
      document.getElementById('quick-note').value = '';
      if (res.fraudAlert) toast(`Fraud Alert ${res.fraudAlert.alertId} triggered!`, 'warning');
      else toast(`${res.type} completed!`);
      await loadAllData();
      showTransactionReceipt(res);
    } catch (err) {
      toast(err.message, 'error');
      await loadAllData();
    }
  };

  // Full Transfer
  document.getElementById('full-transfer-form').onsubmit = async (e) => {
    e.preventDefault();
    try {
      const res = await api('/api/transactions/transfer', {
        method: 'POST',
        body: JSON.stringify({
          fromAccount: document.getElementById('trf-from').value,
          toAccount: document.getElementById('trf-to').value.trim(),
          amount: Number(document.getElementById('trf-amount').value),
          description: document.getElementById('trf-note').value.trim()
        })
      });
      document.getElementById('trf-amount').value = '';
      document.getElementById('trf-note').value = '';
      await loadAllData();
      showTransactionReceipt(res);
    } catch (err) {
      toast(err.message, 'error');
      await loadAllData();
    }
  };

  // Open New Account Modal
  document.getElementById('open-account-modal-btn').onclick = () => {
    openModal('Open Additional Account', `
      <form id="open-acc-form" class="stack-form">
        <div class="form-group">
          <label for="new-acc-type">Account Type</label>
          <select id="new-acc-type">
            <option value="Savings">Savings (3.50% p.a.)</option>
            <option value="Checking">Checking (0.50% p.a.)</option>
            <option value="Fixed Deposit">Fixed Deposit (6.80% p.a.)</option>
          </select>
        </div>
        <div class="form-group">
          <label for="new-acc-init">Initial Deposit (₹, optional)</label>
          <input id="new-acc-init" type="number" min="0" step="0.01" value="0" />
        </div>
        <button type="submit" class="btn btn-primary">Create Account</button>
      </form>
    `);
    document.getElementById('open-acc-form').onsubmit = async (e) => {
      e.preventDefault();
      try {
        await api('/api/accounts', {
          method: 'POST',
          body: JSON.stringify({
            accountType: document.getElementById('new-acc-type').value,
            initialDeposit: Number(document.getElementById('new-acc-init').value || 0)
          })
        });
        closeModal();
        toast('New bank account opened!');
        await loadAllData();
      } catch (err) {
        toast(err.message, 'error');
      }
    };
  };

  // Transaction Filters & CSV
  ['tx-account-filter', 'tx-type-filter', 'tx-status-filter'].forEach(id => {
    document.getElementById(id).onchange = loadFilteredTransactions;
  });
  let searchTimer;
  document.getElementById('tx-search').oninput = () => {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(loadFilteredTransactions, 250);
  };
  document.getElementById('export-csv-btn').onclick = () => {
    const acc = document.getElementById('tx-account-filter').value;
    window.open(`/api/transactions/export?accountNumber=${encodeURIComponent(acc)}&token=${encodeURIComponent(state.token)}`, '_blank');
  };

  // New Goal Modal
  document.getElementById('new-goal-btn').onclick = () => {
    const accOpts = state.accounts.map(a => `<option value="${escapeHtml(a.accountNumber)}">${escapeHtml(a.accountType)} (${escapeHtml(a.maskedNumber)})</option>`).join('');
    openModal('Create Savings Goal', `
      <form id="create-goal-form" class="stack-form">
        <div class="form-group">
          <label for="goal-title">Goal Title</label>
          <input id="goal-title" type="text" required placeholder="e.g. Emergency Fund, MacBook Pro" />
        </div>
        <div class="form-group">
          <label for="goal-target">Target Amount (₹)</label>
          <input id="goal-target" type="number" min="1" step="0.01" required placeholder="50000" />
        </div>
        <div class="form-group">
          <label for="goal-acc">Linked Funding Account</label>
          <select id="goal-acc">${accOpts}</select>
        </div>
        <button type="submit" class="btn btn-primary">Create Goal</button>
      </form>
    `);
    document.getElementById('create-goal-form').onsubmit = async (e) => {
      e.preventDefault();
      try {
        await api('/api/goals', {
          method: 'POST',
          body: JSON.stringify({
            title: document.getElementById('goal-title').value.trim(),
            targetAmount: Number(document.getElementById('goal-target').value),
            accountNumber: document.getElementById('goal-acc').value
          })
        });
        closeModal();
        toast('Savings goal created!');
        await loadAllData();
      } catch (err) {
        toast(err.message, 'error');
      }
    };
  };

  // New Beneficiary Modal
  document.getElementById('new-payee-btn').onclick = () => {
    openModal('Add Saved Beneficiary', `
      <form id="add-payee-form" class="stack-form">
        <div class="form-group">
          <label for="payee-nick">Nickname</label>
          <input id="payee-nick" type="text" required placeholder="e.g. Palak, Mom, Rent" />
        </div>
        <div class="form-group">
          <label for="payee-acc">SmartBank Account Number</label>
          <input id="payee-acc" type="text" required placeholder="e.g. 194478088509 or 1001" />
        </div>
        <div class="form-group">
          <label for="payee-bank">Bank Label</label>
          <input id="payee-bank" type="text" value="SmartBank" />
        </div>
        <button type="submit" class="btn btn-primary">Save Beneficiary</button>
      </form>
    `);
    document.getElementById('add-payee-form').onsubmit = async (e) => {
      e.preventDefault();
      try {
        await api('/api/beneficiaries', {
          method: 'POST',
          body: JSON.stringify({
            nickname: document.getElementById('payee-nick').value.trim(),
            accountNumber: document.getElementById('payee-acc').value.trim(),
            bankName: document.getElementById('payee-bank').value.trim()
          })
        });
        closeModal();
        toast('Beneficiary saved!');
        await loadAllData();
      } catch (err) {
        toast(err.message, 'error');
      }
    };
  };

  // Fraud Filter, Simulator & Rules
  document.querySelectorAll('#fraud-filter-tabs .seg-btn').forEach(btn => {
    btn.onclick = () => {
      state.fraudFilter = btn.dataset.fstatus;
      document.querySelectorAll('#fraud-filter-tabs .seg-btn').forEach(b => b.classList.toggle('active', b === btn));
      renderFraudView();
    };
  });

  document.getElementById('sim-type').onchange = (e) => {
    document.getElementById('sim-target-group').classList.toggle('hidden', e.target.value !== 'TRANSFER');
  };

  document.getElementById('fraud-sim-form').onsubmit = async (e) => {
    e.preventDefault();
    try {
      const res = await api('/api/fraud/simulate', {
        method: 'POST',
        body: JSON.stringify({
          accountNumber: document.getElementById('sim-account').value.trim(),
          type: document.getElementById('sim-type').value,
          targetAccount: document.getElementById('sim-target').value.trim(),
          amount: Number(document.getElementById('sim-amount').value),
          repeatCount: Number(document.getElementById('sim-repeat').value)
        })
      });
      const box = document.getElementById('sim-results');
      box.classList.remove('hidden');
      box.innerHTML = `<div class="small"><strong>Simulated ${res.simulatedCount} transaction(s):</strong> ${res.alertsTriggered} alert(s) triggered</div>`
        + (res.results || []).map(r => `
          <div class="sim-row ${r.flagged ? 'flagged' : ''}">
            <strong class="mono">${escapeHtml(r.transactionId)}</strong> • ${escapeHtml(formatINR(r.amount))}
            ${r.flagged ? `→ <strong>ALERT ${escapeHtml(r.alert.alertId)}</strong> (${escapeHtml(r.alert.reasonSummary)})` : '→ Normal'}
          </div>
        `).join('');
      await loadAllData();
    } catch (err) {
      toast(err.message, 'error');
    }
  };

  document.getElementById('fraud-rules-form').onsubmit = async (e) => {
    e.preventDefault();
    try {
      const res = await api('/api/fraud/rules', {
        method: 'PUT',
        body: JSON.stringify({
          highValueLimit: Number(document.getElementById('rule-high-val').value),
          unusualAmountMultiplier: Number(document.getElementById('rule-unusual-mult').value),
          maxTransactionsInWindow: Number(document.getElementById('rule-max-tx').value),
          frequencyWindowMinutes: Number(document.getElementById('rule-freq-min').value),
          maxSameAmountInWindow: Number(document.getElementById('rule-max-repeat').value),
          maxTransfersInWindow: Number(document.getElementById('rule-max-trf').value)
        })
      });
      toast(res.message || 'Fraud rules updated.');
      await loadAllData();
    } catch (err) {
      toast(err.message, 'error');
    }
  };

  // Profile & Password
  document.getElementById('profile-form').onsubmit = async (e) => {
    e.preventDefault();
    try {
      const res = await api('/api/auth/profile', {
        method: 'PUT',
        body: JSON.stringify({
          fullName: document.getElementById('prof-name').value.trim(),
          email: document.getElementById('prof-email').value.trim(),
          phone: document.getElementById('prof-phone').value.trim()
        })
      });
      state.user = res.user;
      toast(res.message || 'Profile saved.');
      await loadAllData();
    } catch (err) {
      toast(err.message, 'error');
    }
  };

  document.getElementById('password-form').onsubmit = async (e) => {
    e.preventDefault();
    try {
      const res = await api('/api/auth/password', {
        method: 'PUT',
        body: JSON.stringify({
          currentPassword: document.getElementById('pwd-current').value,
          newPassword: document.getElementById('pwd-new').value,
          confirmPassword: document.getElementById('pwd-confirm').value
        })
      });
      document.getElementById('password-form').reset();
      toast(res.message || 'Password updated.');
    } catch (err) {
      toast(err.message, 'error');
    }
  };

  // Modal Close
  document.getElementById('modal-close-btn').onclick = closeModal;
  document.getElementById('modal-backdrop').onclick = (e) => {
    if (e.target.id === 'modal-backdrop') closeModal();
  };
}

// -----------------------------------------------------------------
// Boot
// -----------------------------------------------------------------

window.closeModal = closeModal;

document.addEventListener('DOMContentLoaded', async () => {
  initEvents();
  await checkHealth();
  if (state.token) {
    await enterDashboard();
  }
});
