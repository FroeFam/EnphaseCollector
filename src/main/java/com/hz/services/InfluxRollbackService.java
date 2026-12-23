package com.hz.services;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.hz.configuration.EnphaseCollectorProperties;
import com.hz.configuration.InfluxMigrationEnabled;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static com.hz.configuration.Profiles.INFLUXDB;
import static com.hz.services.InfluxHttpClient.DATABASE;
import static com.hz.services.InfluxHttpClient.identifier;

/**
 * Says whether going back to the old 1.8 server now would lose anything, judged from what that server holds.
 * READY is given only when every condition has been seen to hold.
 */
@Service
@Profile(INFLUXDB)
@Conditional(InfluxMigrationEnabled.class)
@Log4j2
public class InfluxRollbackService {

	private static final Duration COMPARED = Duration.ofDays(7);
	private static final Duration STUCK = Duration.ofSeconds(30);
	// Reading times come from the gateway clock, which may be minutes ahead of or behind this one
	private static final Duration MINIMUM_RECENT = Duration.ofMinutes(10);
	// Explicit, as InfluxQL otherwise ends a GROUP BY time() at now() and hides readings with later times
	private static final Duration AHEAD = Duration.ofDays(1);
	private static final String ALL_MEASUREMENTS = identifier(InfluxHttpClient.RETENTION_POLICY) + "./.*/";

	public enum Readiness { CHECKING, READY, NOT_READY }

	// from and to give the affected time range, when there is one
	public record Status(Readiness status, String reason, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant from, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant to, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant newestReading, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant checkedAt) {
	}

	private final InfluxMirrorService mirror;
	private final InfluxMigrationSettings settings;
	private final Duration recent;
	private final InfluxHttpClient source;
	private final InfluxHttpClient target;
	private volatile Status last = new Status(Readiness.CHECKING, "Not checked yet", null, null, null, null);
	private volatile boolean stale = true;
	private Thread refresher;

	@Autowired
	public InfluxRollbackService(EnphaseCollectorProperties properties, InfluxMirrorService mirror) {
		this(properties, mirror, new InfluxMigrationSettings());
	}

	public InfluxRollbackService(EnphaseCollectorProperties properties, InfluxMirrorService mirror, InfluxMigrationSettings settings) {
		this.mirror = mirror;
		this.settings = settings;
		Duration intervals = Duration.ofMillis(3L * properties.getRefreshSeconds());
		this.recent = intervals.compareTo(MINIMUM_RECENT) > 0 ? intervals : MINIMUM_RECENT;
		this.source = InfluxHttpClient.source(properties, settings, settings.getMirrorTimeout());
		this.target = InfluxHttpClient.target(properties, settings, settings.getMirrorTimeout());
	}

	// Never blocks.  The check runs in the background, at most once per refresh time.
	public synchronized Status status() {
		Status cached = last;
		boolean old = stale || cached.checkedAt() == null
				|| !settings.getClock().instant().isBefore(cached.checkedAt().plus(settings.getRollbackRefresh()));
		if (old && (refresher == null || !refresher.isAlive())) {
			refresher = Thread.ofVirtual().name("influx-rollback").start(this::refresh);
		}
		if (cached.status() != Readiness.READY) {
			return cached;
		}
		// Trouble seen by the mirror shows at once, without waiting for the next check
		InfluxMirrorService.Status queue = mirror.status();
		Status trouble = mirrorProblem(queue, cached.newestReading(), cached.checkedAt());
		boolean stuck = mirror.waiting().compareTo(STUCK) > 0;
		if (queue.gapFrom() != null || queue.lastError() != null || stuck) {
			return trouble;
		}
		return cached;
	}

	void invalidate() {
		stale = true;
		if (last.status() == Readiness.READY) {
			last = new Status(Readiness.CHECKING, "Checking again", null, null, last.newestReading(), last.checkedAt());
		}
	}

	public synchronized Status refreshNow() {
		refresh();
		return last;
	}

	private void refresh() {
		stale = false;
		Instant now = settings.getClock().instant();
		try {
			last = evaluate(now);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (Exception e) {
			log.warn("InfluxDB rollback check failed: {}", e.getMessage());
			last = notReady(e.getMessage(), null, null, null, now);
		}
	}

	private Status evaluate(Instant now) throws IOException, InterruptedException {
		Instant newest;
		try {
			if (!source.serverVersion().startsWith("1.")) {
				return notReady("The old server is not InfluxDB 1.x", null, null, null, now);
			}
			if (!hasDatabase()) {
				return notReady("The old server has no database " + DATABASE + ", or the user may not read it", null, null, null, now);
			}
			newest = newestReading();
		} catch (IOException e) {
			return notReady("The old server does not answer. " + e.getMessage(), null, null, null, now);
		}
		if (newest == null || newest.isBefore(now.minus(recent))) {
			mirror.awaitEmpty(settings.getDrainWait());
			InfluxMirrorService.Status queue = mirror.status();
			return queue.queuedReadings() > 0 || queue.gapFrom() != null ? mirrorProblem(queue, newest, now)
					: notReady("The newest reading on the old server is not recent", newest, null, newest, now);
		}
		return compare(newest, now);
	}

	private Status mirrorProblem(InfluxMirrorService.Status queue, Instant newest, Instant checked) {
		if (queue.gapFrom() != null) {
			return notReady("Readings were not written to the old server. Run 'Complete the old server'.", queue.gapFrom(), queue.gapTo(), newest, checked);
		}
		String why = queue.lastError() == null ? "" : " " + queue.lastError();
		return notReady(queue.queuedReadings() + " readings are still waiting to be written to the old server." + why,
				queue.oldestQueued(), null, newest, checked);
	}

	// In every hour of the last days the old server must hold at least as many points per metric as 2.x
	private Status compare(Instant newest, Instant now) throws InterruptedException {
		Instant start = now.minus(COMPARED).truncatedTo(ChronoUnit.HOURS);
		String query = "SELECT count(\"value\") FROM " + ALL_MEASUREMENTS + " WHERE time >= " + start.toEpochMilli()
				+ "ms AND time <= " + now.plus(AHEAD).toEpochMilli() + "ms GROUP BY time(1h) fill(none)";
		Map<String, Long> expected;
		Map<String, Long> actual;
		try {
			expected = hourlyCounts(target, query);
		} catch (IOException e) {
			return notReady("Cannot compare with InfluxDB 2.x. If it is lost, restore the old settings now. " + e.getMessage(), null, null, newest, now);
		}
		// Whatever 2.x was just seen to hold was queued for the old server before, so it is there once the queue is empty
		mirror.awaitEmpty(settings.getDrainWait());
		InfluxMirrorService.Status queue = mirror.status();
		if (queue.queuedReadings() > 0 || queue.gapFrom() != null) {
			return mirrorProblem(queue, newest, now);
		}
		try {
			actual = hourlyCounts(source, query);
		} catch (IOException e) {
			return notReady("The old server does not answer. " + e.getMessage(), null, null, newest, now);
		}
		TreeSet<Long> hours = new TreeSet<>();
		Set<String> metrics = new TreeSet<>();
		expected.forEach((key, count) -> {
			if (actual.getOrDefault(key, 0L) < count) {
				int split = key.indexOf(' ');
				hours.add(Long.parseLong(key.substring(0, split)));
				metrics.add(key.substring(split + 1));
			}
		});
		if (!hours.isEmpty()) {
			return notReady("The old server lacks readings of %d metrics. Run 'Complete the old server'.".formatted(metrics.size()),
					Instant.ofEpochMilli(hours.first()), Instant.ofEpochMilli(hours.last()).plus(1, ChronoUnit.HOURS), newest, now);
		}
		return new Status(Readiness.READY, "The old server holds every reading of the last 7 days. 'Complete the old server' compares everything.", null, null, newest, now);
	}

	private Status notReady(String reason, Instant from, Instant to, Instant newest, Instant checked) {
		return new Status(Readiness.NOT_READY, reason, from, to, newest, checked);
	}

	private boolean hasDatabase() throws IOException {
		for (JsonNode row : source.query("SHOW DATABASES").path(0).path("values")) {
			if (DATABASE.equals(row.path(0).asText())) {
				return true;
			}
		}
		return false;
	}

	private Instant newestReading() throws IOException {
		long newest = Long.MIN_VALUE;
		for (JsonNode series : source.query("SELECT \"value\" FROM " + ALL_MEASUREMENTS + " ORDER BY time DESC LIMIT 1")) {
			newest = Math.max(newest, series.path("values").path(0).path(0).asLong(Long.MIN_VALUE));
		}
		return newest == Long.MIN_VALUE ? null : Instant.ofEpochMilli(newest);
	}

	// Keyed by "hour metric"
	private Map<String, Long> hourlyCounts(InfluxHttpClient server, String query) throws IOException {
		Map<String, Long> counts = new HashMap<>();
		server.query(query).forEach(series -> series.path("values").forEach(row -> {
			if (row.path(1).asLong(0) > 0) {
				counts.merge(row.path(0).asLong() + " " + series.path("name").asText(), row.path(1).asLong(), Long::sum);
			}
		}));
		return counts;
	}
}
