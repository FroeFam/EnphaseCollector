/*global switchToTab */

// The Migration tab: InfluxDB 1.8 to 2.x.  Server text only ever goes into textContent.
function setupMigration(contextPath) {
    "use strict";

    const FAST = 2000;
    const SLOW = 30000;
    const AFTER_FAILURE = 5000;
    const STALLED_SECONDS = 60;
    const ACTIVE = ["CHECKING", "RUNNING", "VERIFYING"];
    const METRIC_STATES = {
        WAITING: ["fa-clock has-text-grey", "waiting"],
        COPYING: ["fa-sync has-text-info", "copying"],
        VERIFIED: ["fa-check has-text-success", "verified"],
        FAILED: ["fa-times has-text-danger", "failed"]
    };
    const READINESS = {
        READY: ["is-success is-light", "fa-check-circle", "You can go back now"],
        CHECKING: ["", "fa-hourglass-half", "Checking whether you can go back"],
        NOT_READY: ["is-warning is-light", "fa-exclamation-triangle", "Not ready to go back"],
        UNKNOWN: ["", "fa-question-circle", "Cannot tell whether you can go back"]
    };

    const element = (id) => document.getElementById(id);
    const buttons = [element("mig-check-button"), element("mig-start-button"), element("mig-repair-button")];

    let timer = null;
    let sent = 0;           // requests are numbered so that a late answer never replaces a newer one
    let applied = 0;
    let posting = false;
    let busy = false;
    let offline = true;
    let fast = false;
    let followUps = 0;      // a few quick polls, as the server checks the rollback state in the background

    // Only writes changes, so that screen readers are not told the same thing again
    function text(id, value) {
        const target = element(id);
        const next = String(value);
        if (target.textContent !== next) {
            target.textContent = next;
        }
    }

    function show(id, visible) {
        element(id).classList.toggle("is-hidden", !visible);
    }

    function make(tag, content, className) {
        const created = document.createElement(tag);
        created.textContent = content;
        if (className) {
            created.className = className;
        }
        return created;
    }

    function when(instant) {
        return instant ? new Date(instant).toLocaleString(undefined, {dateStyle: "medium", timeStyle: "short"}) : "unknown";
    }

    function number(value) {
        return Number(value).toLocaleString();
    }

    function duration(seconds) {
        const total = Math.max(0, Math.round(seconds));
        const hours = Math.floor(total / 3600);
        const minutes = Math.floor(total % 3600 / 60);
        const parts = [];
        if (hours > 0) {
            parts.push(hours + " h");
        }
        if (hours > 0 || minutes > 0) {
            parts.push(minutes + " min");
        }
        parts.push(total % 60 + " s");
        return parts.join(" ");
    }

    function renderButtons() {
        buttons.forEach((button) => {
            button.disabled = offline || posting || busy;
        });
    }

    function renderReadiness(state) {
        const [colour, icon, title] = READINESS[state];
        element("mig-rollback").className = "notification " + colour;
        element("mig-rollback").dataset.status = state;
        element("mig-rollback-icon").className = "fas " + icon;
        text("mig-rollback-title", title);
    }

    function renderRollback(rollback, mirror) {
        renderReadiness(rollback.status);
        text("mig-rollback-reason", rollback.reason || "");
        show("mig-rollback-range", Boolean(rollback.from));
        if (rollback.from) {
            text("mig-rollback-range", "Affected time: from " + when(rollback.from) +
                (rollback.to ? " to " + when(rollback.to) : " until now"));
        }
        text("mig-rollback-newest", when(rollback.newestReading));
        text("mig-rollback-queue", number(mirror.queuedReadings) +
            (mirror.droppedReadings > 0 ? " (" + number(mirror.droppedReadings) + " dropped)" : ""));
        text("mig-rollback-checked", rollback.checkedAt ? when(rollback.checkedAt) : "not yet");
    }

    function headline(run) {
        const repair = run.direction === "REPAIR";
        switch (run.state) {
        case "CHECKING":
            return "checking both servers";
        case "RUNNING":
        case "VERIFYING":
            return repair ? "completing the old server" : "copying history to InfluxDB 2.x";
        case "READY":
            return "the check passed, nothing is being copied";
        case "DONE":
            return repair ? "the old server has been completed" : "done, your history is on InfluxDB 2.x";
        case "FAILED":
            return "stopped with an error";
        default:
            return "nothing is being copied";
        }
    }

    function renderServers(status) {
        const check = status.check;
        text("mig-source", status.source.host + ":" + status.source.port);
        text("mig-target", status.target.host + ":" + status.target.port + ", organisation " + status.target.org);
        const info = (version, days) => {
            if (!check) {
                return "Not checked yet";
            }
            let result = "Version " + (version || "unknown");
            if (days !== null) {
                result += days === 0 ? ", keeps data forever" : ", keeps data " + number(days) + " days";
            }
            return result;
        };
        text("mig-source-info", info(check && check.sourceVersion, check && check.sourceRetentionDays));
        text("mig-target-info", info(check && check.targetVersion, check && check.targetRetentionDays));
    }

    function renderCheck(check) {
        show("mig-check", Boolean(check));
        if (!check) {
            return;
        }
        element("mig-check").classList.toggle("is-success", check.ok);
        element("mig-check").classList.toggle("is-danger", !check.ok);
        element("mig-check-icon").className = "fas " + (check.ok ? "fa-check-circle" : "fa-times-circle");
        text("mig-check-title", check.ok ? "Check passed" : "The check found problems");
        element("mig-problems").replaceChildren(...check.problems.map((problem) => make("li", problem)));
        show("mig-not-copied", check.notCopied.length > 0);
        element("mig-not-copied-list").replaceChildren(
            ...check.notCopied.map((item) => make("li", item.name + " (" + item.reason + ")")));
    }

    function renderProgress(run) {
        const active = ACTIVE.includes(run.state);
        show("mig-progress", active || run.metricsTotal > 0);
        // Both times are from the server clock, so a wrong browser clock does not matter
        const quiet = run.startedAt && run.lastProgressAt ?
            Date.parse(run.startedAt) / 1000 + run.elapsedSeconds - Date.parse(run.lastProgressAt) / 1000 : 0;
        const stalled = active && quiet > STALLED_SECONDS;
        const repair = run.direction === "REPAIR";
        const steps = {
            CHECKING: "Checking both servers",
            RUNNING: repair ? "Completing the old server: copying" : "Copying to InfluxDB 2.x",
            VERIFYING: "Verifying what was copied",
            DONE: repair ? "Finished completing the old server" : "Finished copying to InfluxDB 2.x",
            FAILED: "Stopped before the end"
        };
        text("mig-step", steps[run.state] || "Waiting");
        text("mig-percent", run.percent);
        const bar = element("mig-bar");
        let colour = "is-primary";
        if (run.state === "FAILED") {
            colour = "is-danger";
        } else if (stalled) {
            colour = "is-warning";
        } else if (run.state === "DONE") {
            colour = "is-success";
        }
        bar.className = "progress " + colour;
        bar.value = run.percent;
        bar.textContent = run.percent + " percent";
        text("mig-points", number(run.pointsDone) + " of " + number(run.pointsTotal));
        text("mig-current", run.currentMetric || "none");
        text("mig-metrics-done", number(run.metricsDone) + " of " + number(run.metricsTotal));
        text("mig-elapsed", duration(run.elapsedSeconds));
        let left = "none";
        if (active) {
            left = run.estimatedSecondsLeft === null ? "not known yet" : "about " + duration(run.estimatedSecondsLeft);
        }
        text("mig-left", left);
        let last = "none";
        if (run.lastProgressAt) {
            last = active ? duration(quiet) + " ago" : when(run.lastProgressAt);
        }
        text("mig-last", last);
        show("mig-stalled", stalled);
    }

    function metricRow() {
        const row = document.createElement("tr");
        const state = document.createElement("td");
        const symbol = document.createElement("i");
        symbol.setAttribute("aria-hidden", "true");
        state.className = "nowrap-whitespace";
        state.append(symbol, document.createElement("span"));
        const points = make("td", "", "has-text-right nowrap-whitespace");
        points.append(document.createElement("span"), make("span", "", "is-hidden-mobile"));
        row.append(document.createElement("td"), state, points);
        return row;
    }

    // Rows are changed in place, so that the list does not jump or lose its scroll position while polling
    function renderMetrics(metrics) {
        show("mig-metrics", metrics.length > 0);
        const body = element("mig-metric-rows");
        while (body.rows.length > metrics.length) {
            body.deleteRow(-1);
        }
        const counts = {};
        // What failed or is being copied first, so that it is never out of sight in a long list
        const order = ["FAILED", "COPYING", "WAITING", "VERIFIED"];
        [...metrics].sort((a, b) => order.indexOf(a.status) - order.indexOf(b.status)).forEach((metric, index) => {
            const row = body.rows[index] || body.appendChild(metricRow());
            const [icon, label] = METRIC_STATES[metric.status];
            const [name, state, points] = row.cells;
            counts[label] = (counts[label] || 0) + 1;
            row.classList.toggle("has-text-weight-bold", metric.status === "COPYING");
            const symbol = "fas mr-1 " + icon;
            if (state.firstChild.className !== symbol) {
                state.firstChild.className = symbol;
            }
            [[name, metric.name], [state.lastChild, label], [points.firstChild, number(metric.pointsDone)],
                [points.lastChild, " of " + number(metric.pointsTotal)]].forEach(([cell, value]) => {
                if (cell.textContent !== value) {
                    cell.textContent = value;
                }
            });
        });
        text("mig-metrics-summary", ["failed", "copying", "waiting", "verified"]
            .filter((label) => counts[label])
            .map((label) => counts[label] + " " + label)
            .join(", "));
    }
    function render(status) {
        const run = status.run;
        const active = ACTIVE.includes(run.state);
        if (busy && !active) {
            followUps = 2;
        }
        busy = active;
        offline = false;
        fast = active || status.rollback.status === "CHECKING";

        show("mig-offline", false);
        text("mig-now", headline(run));
        text("mig-now-percent", run.state === "RUNNING" || run.state === "VERIFYING" ? ", " + run.percent + " percent" : "");
        renderRollback(status.rollback, status.mirror);
        renderServers(status);
        renderCheck(status.check);
        // Problems of a failed check are already listed
        show("mig-error", run.state === "FAILED" && (!status.check || status.check.ok));
        text("mig-error-text", run.error || "");
        renderProgress(run);
        renderMetrics(run.metrics);
        show("mig-next", run.state === "DONE" && run.direction === "COPY");
        renderButtons();
    }

    // Never leave an old "you can go back" on screen when the application cannot be asked
    function renderOffline(message) {
        offline = true;
        renderReadiness("UNKNOWN");
        text("mig-now", "no answer from the application");
        text("mig-now-percent", "");
        text("mig-rollback-reason", "");
        show("mig-rollback-range", false);
        ["mig-rollback-newest", "mig-rollback-queue", "mig-rollback-checked"].forEach((id) => text(id, "unknown"));
        text("mig-offline-text", message);
        show("mig-offline", true);
        renderButtons();
    }

    function isOpen() {
        return !element("migration-data").classList.contains("is-hidden");
    }

    function schedule() {
        clearTimeout(timer);
        if (!isOpen()) {
            return;
        }
        let delay = SLOW;
        if (offline) {
            delay = AFTER_FAILURE;
        } else if (fast || followUps > 0) {
            delay = FAST;
        }
        timer = setTimeout(poll, delay);
    }

    async function request(method, operation) {
        const number = ++sent;
        const options = {method: method, cache: "no-store", signal: AbortSignal.timeout(15000)};
        if (method === "POST") {
            options.headers = {"X-Solar-Migration": "1"};
        }
        try {
            const response = await fetch(contextPath + "/influx-migration/" + operation, options);
            // 409 means another operation is running, and carries the status as well
            if (!response.ok && response.status !== 409) {
                throw new Error(String(response.status));
            }
            const status = await response.json();
            if (number > applied) {
                applied = number;
                render(status);
            }
        } catch (error) {
            console.log("Migration status error " + error.message);
            if (number > applied) {
                applied = number;
                renderOffline(error.message === "404" ?
                    "The migration is switched off in the application now. Reload this page." :
                    "Cannot reach the application. It may be restarting. Trying again.");
            }
        }
    }

    async function poll() {
        clearTimeout(timer);
        if (!isOpen()) {
            return;
        }
        if (followUps > 0) {
            followUps -= 1;
        }
        await request("GET", "status");
        schedule();
    }

    async function post(operation) {
        posting = true;
        renderButtons();
        await request("POST", operation);
        posting = false;
        renderButtons();
        schedule();
    }

    element("migration-event").addEventListener("click", function (event) {
        event.preventDefault();
        switchToTab("main-tab", "migration");
        followUps = 2;
        poll();
    }, false);
    element("mig-check-button").addEventListener("click", () => post("check"), false);
    element("mig-start-button").addEventListener("click", () => post("start"), false);
    element("mig-repair-button").addEventListener("click", () => post("repair"), false);
}
