/* Browser demo of Money Ledger. Made up data only, held in memory. Nothing is sent or stored. */
(function () {
  "use strict";

  var root = document.getElementById("demo-screen");
  if (!root) return;

  var CATEGORIES = ["Food & Drink", "Groceries", "Transport", "Shopping", "Bills", "Savings"];
  var FRIENDS = ["Asha", "Ravi", "Meera"];
  var ALERTS = [
    { payee: "Chai Corner", amount: 60 },
    { payee: "Metro Card Recharge", amount: 200 },
    { payee: "Fresh Basket", amount: 845 },
    { payee: "Pizza Night", amount: 1200 },
    { payee: "Bookshop", amount: 450 }
  ];
  var INCOME = 45000;

  var state, timer;

  function start() {
    clearTimeout(timer);
    state = {
      tab: "home",
      sheet: null,
      offline: false,
      alert: 0,
      entries: [
        entry("Monthly SIP", 5000, "Savings", [], null),
        entry("Electricity Bill", 1340, "Bills", [], null),
        entry("Dinner at Spice Route", 1800, "Food & Drink", ["Asha", "Ravi"], null),
        entry("Fresh Basket", 1265, "Groceries", [], null),
        entry("Auto fare", 140, "Transport", [], null)
      ],
      review: [{ payee: "Corner Store", amount: 230 }]
    };
    render();
  }

  function round2(n) { return Math.round(n * 100) / 100; }

  function entry(payee, total, category, friends, custom) {
    var share = total;
    if (custom !== null) share = custom;
    else if (friends.length) share = round2(total / (friends.length + 1));
    return { payee: payee, total: total, category: category, friends: friends, share: share, queued: false };
  }

  function rupees(n) {
    return "\u20B9" + n.toLocaleString("en-IN", { maximumFractionDigits: 2 });
  }

  function el(tag, attrs) {
    var node = document.createElement(tag);
    Object.keys(attrs || {}).forEach(function (key) {
      if (key === "onclick" || key === "oninput") node[key] = attrs[key];
      else node.setAttribute(key, attrs[key]);
    });
    var children = [].concat.apply([], [].slice.call(arguments, 2));
    for (var i = 0; i < children.length; i++) {
      var child = children[i];
      if (child === null || child === undefined || child === false) continue;
      node.appendChild(typeof child === "string" ? document.createTextNode(child) : child);
    }
    return node;
  }

  function button(label, cls, onclick, extra) {
    var attrs = { type: "button", class: cls, onclick: onclick };
    Object.keys(extra || {}).forEach(function (k) { attrs[k] = extra[k]; });
    return el("button", attrs, label);
  }

  function totals() {
    var burn = 0, savings = 0, owed = 0, byCategory = {};
    state.entries.forEach(function (e) {
      owed += e.total - e.share;
      if (e.category === "Savings") { savings += e.share; return; }
      burn += e.share;
      byCategory[e.category] = (byCategory[e.category] || 0) + e.share;
    });
    return { burn: round2(burn), savings: round2(savings), owed: round2(owed), byCategory: byCategory };
  }

  function stat(label, value, big) {
    return el("div", { class: big ? "d-card d-wide" : "d-card" },
      el("span", { class: "d-label" }, label),
      el("strong", { class: big ? "d-big" : "d-num" }, value));
  }

  function home() {
    var t = totals();
    var rows = Object.keys(t.byCategory)
      .sort(function (a, b) { return t.byCategory[b] - t.byCategory[a]; })
      .map(function (name) {
        var part = Math.round(t.byCategory[name] / t.burn * 100);
        return el("div", { class: "d-row" },
          el("span", {}, name),
          el("span", { class: "d-num-small" }, rupees(round2(t.byCategory[name])) + "  " + part + "%"));
      });
    return [
      stat("Living burn this month", rupees(t.burn), true),
      el("div", { class: "d-two" }, stat("Savings", rupees(t.savings)), stat("Income", rupees(INCOME))),
      el("div", { class: "d-two" }, stat("Owed to me", rupees(t.owed)), stat("I owe", rupees(0))),
      el("h3", { class: "d-title" }, "Where it went"),
      el("div", { class: "d-card d-wide" }, rows)
    ];
  }

  function activity() {
    return state.entries.slice().reverse().map(function (e) {
      var detail = e.category + (e.friends.length ? ", split with " + e.friends.join(", ") : "");
      return el("div", { class: "d-card d-wide d-item" },
        el("div", {},
          el("span", {}, e.payee),
          el("span", { class: "d-label" }, detail),
          el("span", { class: e.queued ? "d-label d-wait" : "d-label d-ok" }, e.queued ? "Queued" : "Synced")),
        el("div", { class: "d-right" },
          el("strong", {}, rupees(e.total)),
          e.share !== e.total ? el("span", { class: "d-label" }, "My share " + rupees(e.share)) : null));
    });
  }

  function review() {
    if (!state.review.length) return [el("p", { class: "d-empty" }, "All caught up")];
    return [el("p", { class: "d-label" }, "Not counted as spending until you confirm.")].concat(
      state.review.map(function (item, index) {
        return el("div", { class: "d-card d-wide d-item" },
          el("div", {}, el("span", {}, item.payee), el("span", { class: "d-label" }, rupees(item.amount))),
          button("Categorize", "d-chip d-on", function () { openSheet(item, index); }));
      }));
  }

  function openSheet(item, reviewIndex) {
    state.sheet = {
      payee: item ? item.payee : "Cash expense",
      amount: item ? item.amount : "",
      manual: !item,
      reviewIndex: reviewIndex === undefined ? null : reviewIndex,
      category: null,
      mode: "me",
      friends: [],
      custom: "",
      error: ""
    };
    render();
  }

  function save() {
    var s = state.sheet;
    var amount = round2(Number(s.amount));
    var friends = s.mode === "me" ? [] : s.friends;
    var custom = s.mode === "custom" ? round2(Number(s.custom)) : null;
    if (!(amount > 0)) s.error = "Enter an amount.";
    else if (!s.category) s.error = "Pick a category.";
    else if (s.mode !== "me" && !friends.length) s.error = "Pick at least one friend.";
    else if (s.mode === "custom" && (s.custom === "" || !(custom >= 0 && custom <= amount))) s.error = "Your share must be between 0 and the total.";
    else s.error = "";
    if (s.error) { render(); return; }

    var added = entry(s.payee, amount, s.category, friends.slice(), custom);
    added.queued = state.offline;
    state.entries.push(added);
    if (s.reviewIndex !== null) state.review.splice(s.reviewIndex, 1);
    state.sheet = null;
    render();
  }

  function later() {
    var s = state.sheet;
    if (!s.manual && s.reviewIndex === null) state.review.push({ payee: s.payee, amount: s.amount });
    state.sheet = null;
    render();
  }

  function field(label, key) {
    return el("label", { class: "d-field" }, label,
      el("input", {
        type: "number", min: "0", step: "any", inputmode: "decimal", value: String(state.sheet[key]),
        oninput: function (event) { state.sheet[key] = event.target.value; }
      }));
  }

  function chips(items, isOn, pick) {
    return el("div", { class: "d-chips" }, items.map(function (item) {
      var name = typeof item === "string" ? item : item[1];
      var key = typeof item === "string" ? item : item[0];
      return button(name, isOn(key) ? "d-chip d-on" : "d-chip", function () { pick(key); render(); },
        { "aria-pressed": String(isOn(key)) });
    }));
  }

  function sheet() {
    var s = state.sheet;
    return el("div", { class: "d-sheet", role: "group", "aria-label": "Add expense" },
      el("strong", {}, s.manual ? "Add expense" : s.payee + ", " + rupees(s.amount)),
      s.manual ? field("Amount", "amount") : null,
      chips(CATEGORIES, function (c) { return s.category === c; }, function (c) { s.category = c; }),
      chips([["me", "Just me"], ["equal", "Split equally"], ["custom", "Custom"]],
        function (m) { return s.mode === m; }, function (m) { s.mode = m; }),
      s.mode !== "me" ? chips(FRIENDS, function (f) { return s.friends.indexOf(f) >= 0; }, function (f) {
        var at = s.friends.indexOf(f);
        if (at >= 0) s.friends.splice(at, 1); else s.friends.push(f);
      }) : null,
      s.mode === "custom" ? field("My share", "custom") : null,
      s.error ? el("p", { class: "d-error", role: "alert" }, s.error) : null,
      el("div", { class: "d-actions" },
        button(s.manual || s.reviewIndex !== null ? "Cancel" : "Later", "d-chip", later),
        button("Save", "d-chip d-on", save)));
  }

  function tabButton(key, label) {
    return button(label, state.tab === key ? "d-tab d-on" : "d-tab", function () {
      state.tab = key;
      state.sheet = null;
      render();
    }, { "aria-pressed": String(state.tab === key) });
  }

  function render() {
    var waiting = state.entries.filter(function (e) { return e.queued; }).length;
    var titles = { home: "Dashboard", activity: "Activity", review: "Needs Review" };
    var body = state.tab === "home" ? home() : state.tab === "activity" ? activity() : review();

    var scroll = root.querySelector(".d-body");
    var top = scroll && scroll.getAttribute("data-tab") === state.tab ? scroll.scrollTop : 0;

    root.textContent = "";
    root.appendChild(el("div", { class: "d-bar" },
      el("strong", {}, titles[state.tab]),
      el("span", { class: waiting ? "d-label d-wait" : "d-label" },
        waiting ? waiting + " waiting for network" : state.offline ? "Offline" : "Synced")));
    var main = el("div", { class: "d-body", "data-tab": state.tab }, body);
    root.appendChild(main);
    main.scrollTop = top;
    if (!state.sheet) {
      root.appendChild(button("+", "d-fab", function () { openSheet(null); }, { "aria-label": "Add expense" }));
    }
    root.appendChild(el("nav", { class: "d-tabs" },
      tabButton("home", "Dashboard"),
      tabButton("activity", "Activity"),
      tabButton("review", "Review (" + state.review.length + ")")));
    if (state.sheet) root.appendChild(sheet());
  }

  document.getElementById("demo-pay").onclick = function () {
    openSheet(ALERTS[state.alert++ % ALERTS.length]);
    /* On a narrow screen the phone sits below the buttons, so bring the sheet into view. */
    root.scrollIntoView({ block: "nearest", behavior: "smooth" });
  };
  document.getElementById("demo-offline").onclick = function () {
    state.offline = !state.offline;
    this.setAttribute("aria-pressed", String(state.offline));
    this.textContent = state.offline ? "Go back online" : "Go offline";
    if (!state.offline) state.entries.forEach(function (e) { e.queued = false; });
    render();
  };
  document.getElementById("demo-reset").onclick = function () {
    var off = document.getElementById("demo-offline");
    off.textContent = "Go offline";
    off.setAttribute("aria-pressed", "false");
    start();
  };

  start();
})();
