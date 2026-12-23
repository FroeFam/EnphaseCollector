package com.hz;

import com.codeborne.selenide.WebDriverRunner;
import com.hz.configuration.TestEnphaseSystemInfoConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.Dimension;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.logging.LogEntry;
import org.openqa.selenium.logging.LogType;
import org.openqa.selenium.remote.Augmenter;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.BrowserWebDriverContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;

import static com.codeborne.selenide.CollectionCondition.size;
import static com.codeborne.selenide.Condition.attribute;
import static com.codeborne.selenide.Condition.disabled;
import static com.codeborne.selenide.Condition.enabled;
import static com.codeborne.selenide.Condition.exactText;
import static com.codeborne.selenide.Condition.hidden;
import static com.codeborne.selenide.Condition.text;
import static com.codeborne.selenide.Condition.visible;
import static com.codeborne.selenide.Selenide.$;
import static com.codeborne.selenide.Selenide.$$;
import static com.codeborne.selenide.Selenide.executeJavaScript;
import static com.codeborne.selenide.Selenide.open;
import static com.codeborne.selenide.Selenide.refresh;
import static org.assertj.core.api.Assertions.assertThat;

// B9: the Migration tab in a browser.  Screenshots are written to .work when that folder exists.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"testing", "influxdb"})
@Import(TestEnphaseSystemInfoConfig.class)
@Testcontainers
class InfluxMigrationBrowserTest {

	private static final String MARKUP = "<b>markup</b>";
	private static final Duration LONG = Duration.ofSeconds(30);

	@Container
	static BrowserWebDriverContainer<?> chrome = new BrowserWebDriverContainer<>()
			.withCapabilities(new ChromeOptions().addArguments("--headless=new"))
			.withAccessToHost(true);

	@LocalServerPort
	int appPort;

	private RemoteWebDriver driver;

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		InfluxServers.emptySource();
		InfluxServers.emptyTarget(InfluxServers.V210);
		seed();
		registry.add("envoy.influxdbResource.host", () -> "127.0.0.1");
		registry.add("envoy.influxdbResource.port", () -> InfluxServers.v2(InfluxServers.V210).getFirstMappedPort());
		registry.add("envoy.influxdbResource.token", () -> InfluxServers.TOKEN);
		registry.add("envoy.influxdbMigrationSource.host", () -> "127.0.0.1");
		registry.add("envoy.influxdbMigrationSource.port", () -> InfluxServers.v18().getFirstMappedPort());
		registry.add("envoy.influxdbMigrationSource.user", () -> InfluxServers.USER);
		registry.add("envoy.influxdbMigrationSource.password", () -> InfluxServers.PASSWORD);
	}

	// Three days, up to now so that going back can be READY
	private static void seed() {
		long now = Instant.now().toEpochMilli();
		List<String> lines = new ArrayList<>();
		for (int i = 0; i < 144; i++) {
			long time = now - i * Duration.ofMinutes(30).toMillis();
			lines.add("solar.production.current value=" + i + " " + time);
			lines.add("solar.consumption.current value=" + i + " " + time);
			lines.add(MARKUP + " value=" + i + " " + time);
		}
		InfluxServers.write18(lines.toArray(String[]::new));
	}

	@Test
	void migrationTab() throws IOException {
		ChromeOptions options = new ChromeOptions().addArguments("--headless=new");
		options.setCapability("goog:loggingPrefs", Map.of("browser", "ALL"));
		RemoteWebDriver driver = browser(options);
		driver.manage().window().setSize(new Dimension(1200, 2600));
		open("http://host.testcontainers.internal:%d/solar".formatted(appPort));

		$("#migration-event").click();
		$("#mig-source").shouldHave(text("127.0.0.1:"), LONG);
		$("#mig-check-button").shouldBe(enabled).click();
		$("#mig-check-title").shouldHave(exactText("Check passed"), LONG);
		$("#mig-next").shouldBe(hidden);

		$("#mig-start-button").shouldBe(enabled).click();
		$("#mig-step").shouldHave(exactText("Finished copying to InfluxDB 2.x"), LONG);
		$("#mig-percent").shouldHave(exactText("100"));
		$("#mig-next").shouldBe(visible);
		$("#mig-rollback").shouldHave(attribute("data-status", "READY"), LONG);
		$("#mig-rollback-title").shouldHave(exactText("You can go back now"));
		assertMarkupIsText();
		screenshot(driver, "migration-ready-done.png");

		refresh();
		$("#migration-event").click();
		$("#mig-step").shouldHave(exactText("Finished copying to InfluxDB 2.x"), LONG);
		$("#mig-points").shouldHave(text("432 of"));
		$$("#mig-metric-rows tr").shouldHave(size(3));
		assertMarkupIsText();

		// a failing status request is shown, takes back READY and recovers by itself
		executeJavaScript("window.realFetch = window.fetch; window.fetch = () => Promise.reject(new Error('down'));");
		$("#migration-event").click();
		$("#mig-offline").shouldHave(text("Cannot reach the application"), LONG);
		$("#mig-rollback").shouldHave(attribute("data-status", "UNKNOWN"));
		$("#mig-start-button").shouldBe(disabled);
		executeJavaScript("window.fetch = window.realFetch;");
		$("#mig-offline").shouldBe(hidden, LONG);
		$("#mig-rollback").shouldHave(attribute("data-status", "READY"), LONG);

		// a stalled run and a server that is behind, made up from the real status
		executeJavaScript("""
				window.fetch = async (url, options) => {
				    const status = await (await window.realFetch(url, options)).json();
				    Object.assign(status.run, {state: "RUNNING", elapsedSeconds: 120, lastProgressAt: status.run.startedAt});
				    Object.assign(status.rollback, {status: "NOT_READY", reason: "made-up reason", from: status.run.startedAt});
				    return new Response(JSON.stringify(status));
				};""");
		$("#migration-event").click();
		$("#mig-stalled").shouldBe(visible, LONG);
		$("#mig-rollback-title").shouldHave(exactText("Not ready to go back"));
		$("#mig-rollback-reason").shouldHave(exactText("made-up reason"));
		$("#mig-rollback-range").shouldHave(text("Affected time: from"));
		$("#mig-check-button").shouldBe(disabled);
		$("#mig-start-button").shouldBe(disabled);
		$("#mig-repair-button").shouldBe(disabled);
		executeJavaScript("window.fetch = window.realFetch;");
		$("#mig-stalled").shouldBe(hidden, LONG);
		$("#mig-start-button").shouldBe(enabled);

		driver.manage().window().setSize(new Dimension(375, 2600));
		assertThat((Long) executeJavaScript("return window.innerWidth;")).isEqualTo(375L);
		assertThat((Long) executeJavaScript("return document.getElementById('migration-data').scrollWidth - document.getElementById('migration-data').clientWidth;"))
				.isZero();
		screenshot(driver, "migration-375px.png");

		// proves that the console is captured before relying on it
		executeJavaScript("console.log('end of migration test');");
		List<String> console = driver.manage().logs().get(LogType.BROWSER).getAll().stream()
				.filter(entry -> entry.getLevel().intValue() >= Level.INFO.intValue())
				.map(LogEntry::getMessage)
				.toList();
		assertThat(console).anyMatch(message -> message.contains("end of migration test"))
				.noneMatch(message -> message.contains("Content Security Policy"));
	}

	/*
	 * Screenshots for review, in .work/ui: the existing tabs and the Migration tab in each state, the states made
	 * from stubbed status JSON.  Run with -Dtest=InfluxMigrationBrowserTest#screens
	 */
	@Test
	void screens() throws IOException {
		RemoteWebDriver driver = browser(new ChromeOptions().addArguments("--headless=new"));
		driver.manage().window().setSize(new Dimension(1280, 1400));
		open("http://host.testcontainers.internal:%d/solar".formatted(appPort));
		for (String tab : List.of("live", "qna")) {
			$("#" + tab + "-event").click();
			com.codeborne.selenide.Selenide.sleep(1500);
			screenshot(driver, "ui/existing-" + tab + ".png");
		}

		$("#migration-event").click();
		$("#mig-check-button").shouldBe(enabled, LONG);
		for (Screen screen : Screen.values()) {
			capture(driver, screen, 1280, screen.height);
		}
		for (Screen screen : List.of(Screen.NOT_STARTED, Screen.RUNNING, Screen.FAILED, Screen.NOT_READY)) {
			capture(driver, screen, 375, screen.height + 700);
			assertThat((Long) executeJavaScript("return document.getElementById('migration-data').scrollWidth - document.getElementById('migration-data').clientWidth;"))
					.isZero();
		}
	}

	private enum Screen {
		NOT_STARTED(1200, "Checking whether you can go back", "nothing is being copied"),
		RUNNING(1900, "You can go back now", "copying history"),
		STALLED(1900, "You can go back now", "copying history"),
		CHECK_FAILED(1400, "You can go back now", "stopped with an error"),
		FAILED(2100, "You can go back now", "stopped with an error"),
		NOT_READY(2200, "Not ready to go back", "done, your history is on InfluxDB 2.x"),
		DONE(2200, "You can go back now", "done, your history is on InfluxDB 2.x");

		private final int height;
		private final String title;
		private final String now;

		Screen(int height, String title, String now) {
			this.height = height;
			this.title = title;
			this.now = now;
		}
	}

	// Every status request from here on answers with the made up state
	private void capture(RemoteWebDriver driver, Screen screen, int width, int height) throws IOException {
		driver.manage().window().setSize(new Dimension(width, height));
		executeJavaScript("const body = arguments[0]; window.fetch = async () => new Response(body);",
				new ObjectMapper().writeValueAsString(status(screen)));
		$("#migration-event").click();
		$("#mig-rollback-title").shouldHave(exactText(screen.title), LONG);
		$("#mig-now").shouldHave(text(screen.now), LONG);
		if (screen == Screen.STALLED) {
			$("#mig-stalled").shouldBe(visible);
		}
		screenshot(driver, "ui/" + screen.name().toLowerCase().replace('_', '-') + "-" + width + ".png");
	}

	// 44 metrics, as a system with 40 panels has
	private static Map<String, Object> status(Screen screen) {
		String time = "2026-03-01T10:15:00Z";
		String state = switch (screen) {
			case NOT_STARTED -> "IDLE";
			case RUNNING, STALLED -> "RUNNING";
			case CHECK_FAILED, FAILED -> "FAILED";
			default -> "DONE";
		};
		boolean started = screen != Screen.NOT_STARTED;
		boolean copied = started && screen != Screen.CHECK_FAILED;
		boolean finished = state.equals("DONE");
		List<Object> metrics = new ArrayList<>();
		for (int i = 0; copied && i < 44; i++) {
			String metric;
			if (finished || i < 17) {
				metric = "VERIFIED";
			} else if (i > 17) {
				metric = "WAITING";
			} else {
				metric = screen == Screen.FAILED ? "FAILED" : "COPYING";
			}
			long done = metric.equals("VERIFIED") ? 35040 : metric.equals("WAITING") ? 0 : 12000;
			metrics.add(map("name", "solar.panel.1212000000" + (10 + i), "status", metric, "pointsDone", done, "pointsTotal", 35040));
		}
		long total = metrics.size() * 35040L;
		long done = finished ? total : copied ? 17 * 35040 + 12000 : 0;
		String problem = "InfluxDB 2.x keeps data for 30 days but the old server keeps it for 365 days. Raise the retention of the bucket, then check again.";
		String error = screen == Screen.CHECK_FAILED ? problem : screen == Screen.FAILED ? "InfluxDB 2.x: Failed to connect to influxdb2" : null;
		Object check = !started ? null : map("ok", screen != Screen.CHECK_FAILED,
				"problems", screen == Screen.CHECK_FAILED ? List.of(problem) : List.of(),
				"notCopied", List.of(map("name", "weather", "reason", "has tags")),
				"sourceVersion", "1.8.10", "targetVersion", "2.7.12",
				"sourceRetentionDays", 365, "targetRetentionDays", screen == Screen.CHECK_FAILED ? 30 : 365, "checkedAt", time);
		boolean notReady = screen == Screen.NOT_READY;
		String reason = "The old server holds every reading of the last 7 days. 'Complete the old server' compares everything.";
		if (!started) {
			reason = "Not checked yet";
		} else if (notReady) {
			reason = "240 readings are still waiting to be written to the old server. Old server: timeout";
		}
		return map("source", map("host", "influxdb", "port", 8086),
				"target", map("host", "influxdb2", "port", 8086, "org", "hzindustries"),
				"run", map("state", state, "direction", started ? "COPY" : null, "error", error,
						"startedAt", started ? time : null,
						"lastProgressAt", !started ? null : screen == Screen.STALLED ? time : "2026-03-01T10:18:18Z",
						"percent", total == 0 ? 0 : done * 100 / total, "pointsDone", done, "pointsTotal", total,
						"currentMetric", state.equals("RUNNING") ? "solar.panel.121200000027" : null,
						"metricsDone", finished ? 44 : copied ? 17 : 0, "metricsTotal", metrics.size(),
						"elapsedSeconds", started ? 200 : 0,
						"estimatedSecondsLeft", state.equals("RUNNING") ? 312 : null, "metrics", metrics),
				"check", check,
				"mirror", map("queuedReadings", notReady ? 240 : 0, "droppedReadings", 0),
				"rollback", map("status", !started ? "CHECKING" : notReady ? "NOT_READY" : "READY", "reason", reason,
						"from", notReady ? "2026-03-01T09:15:00Z" : null, "to", null,
						"newestReading", started ? time : null, "checkedAt", started ? time : null));
	}

	// Like Map.of, but keeps null values
	private static Map<String, Object> map(Object... pairs) {
		Map<String, Object> result = new LinkedHashMap<>();
		for (int i = 0; i < pairs.length; i += 2) {
			result.put((String) pairs[i], pairs[i + 1]);
		}
		return result;
	}

	private RemoteWebDriver browser(ChromeOptions options) {
		org.testcontainers.Testcontainers.exposeHostPorts(appPort);
		driver = new RemoteWebDriver(chrome.getSeleniumAddress(), options, false);
		WebDriverRunner.setWebDriver(driver);
		return driver;
	}

	// The browser container runs one session at a time
	@AfterEach
	void quit() {
		driver.quit();
	}
	private void assertMarkupIsText() {
		$$("#mig-metric-rows td").findBy(exactText(MARKUP)).shouldBe(visible);
		$$("#mig-metric-rows b").shouldHave(size(0));
	}

	private void screenshot(RemoteWebDriver driver, String name) throws IOException {
		Path work = Path.of(".work");
		if (Files.isDirectory(work)) {
			Files.write(work.resolve(name), driver.getScreenshotAs(OutputType.BYTES));
		}
	}
}
