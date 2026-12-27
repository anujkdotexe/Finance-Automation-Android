/* Writes the beta access request as an email. The visitor sends it; this page sends and stores nothing. */
(function () {
  "use strict";

  var TO = "kondawaranuj2@gmail.com";
  var SUBJECT = "Request for Money Ledger beta access";

  function body(name, email) {
    return [
      "Dear Anuj,",
      "",
      "I would like to join the closed beta of Money Ledger for Android.",
      "",
      "Name: " + name,
      "Google account email: " + email,
      "",
      "Please add this account as a tester and let me know how to install the app.",
      "",
      "Thank you,",
      name
    ].join("\r\n");
  }

  function link(kind, name, email) {
    var subject = encodeURIComponent(SUBJECT);
    var text = encodeURIComponent(body(name, email));
    if (kind === "gmail") {
      return "https://mail.google.com/mail/?view=cm&fs=1&to=" + encodeURIComponent(TO) + "&su=" + subject + "&body=" + text;
    }
    return "mailto:" + TO + "?subject=" + subject + "&body=" + text;
  }

  document.getElementById("beta-form").addEventListener("submit", function (event) {
    event.preventDefault();
    var kind = event.submitter ? event.submitter.value : "app";
    var name = document.getElementById("beta-name").value.trim();
    var email = document.getElementById("beta-email").value.trim();
    var status = document.getElementById("beta-status");
    if (!name) {
      status.textContent = "Enter your name.";
      return;
    }
    var url = link(kind, name, email);
    if (kind === "gmail") window.open(url, "_blank", "noopener");
    else window.location.href = url;
    status.textContent = "Your email is ready. Press Send there to finish your request.";
  });
})();
