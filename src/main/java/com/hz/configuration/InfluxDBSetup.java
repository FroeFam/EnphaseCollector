package com.hz.configuration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.log4j.Log4j2;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.hz.configuration.InfluxDBConfig.SOLAR_DATABASE_NAME;
import static com.hz.configuration.InfluxDBConfig.SOLAR_METRICS_DATABASE_NAME;
import static com.hz.configuration.Profiles.INFLUXDB;

/**
 * Prepares a server accessed with a token.  InfluxDB 2.x needs buckets and a DBRP mapping
 * before it accepts the 1.x style writes and queries this application uses.
 * Does nothing when no token is configured.
 */
@Component
@Profile(INFLUXDB)
@Log4j2
public class InfluxDBSetup {

	private static final String RETENTION_POLICY = "autogen";
	private static final String UPGRADED_BUCKET_NAME = SOLAR_DATABASE_NAME + "/" + RETENTION_POLICY;
	private static final int SECONDS_PER_DAY = 86400;
	private static final int DEFAULT_RETENTION_DAYS = 365;

	private final EnphaseCollectorProperties.InfluxResource influx;
	private final OkHttpClient client = new OkHttpClient();
	private final ObjectMapper mapper = new ObjectMapper();
	private boolean ready;

	public InfluxDBSetup(EnphaseCollectorProperties config) {
		this.influx = config.getInfluxdbResource();
	}

	// Never throws.  False means the server could not be reached, so try again later.
	public synchronized boolean ensureReady() {
		if (ready || !influx.isTokenSet()) {
			return true;
		}
		try {
			setup();
			ready = true;
		} catch (RejectedException e) {
			if (e.isTemporary()) {
				log.warn("InfluxDB setup failed, will retry: {}", e.getMessage());
			} else {
				log.warn("InfluxDB setup not possible ({}). Writing anyway.  Check that organisation '{}' exists and prepare bucket '{}', "
								+ "a default DBRP mapping {}/{} to it and bucket '{}', or use a token allowed to create them",
						e.getMessage(), influx.getOrg(), SOLAR_DATABASE_NAME, SOLAR_DATABASE_NAME, RETENTION_POLICY, SOLAR_METRICS_DATABASE_NAME);
				ready = true;
			}
		} catch (Exception e) {
			log.warn("InfluxDB setup failed, will retry: {}", e.getMessage());
		}
		return ready;
	}

	private void setup() throws IOException {
		if (serverVersion().startsWith("1.")) {
			createDatabase();
			return;
		}

		String orgId = findOrganisation();
		ensureSolarMapping(orgId);
		if (findBucket(orgId, SOLAR_METRICS_DATABASE_NAME) == null) {
			createBucket(orgId, SOLAR_METRICS_DATABASE_NAME, SECONDS_PER_DAY);
		}
	}

	private String serverVersion() throws IOException {
		try (Response response = client.newCall(new Request.Builder().url(url("ping").build()).build()).execute()) {
			if (!response.isSuccessful()) {
				throw new RejectedException(response.code(), "ping returned " + response.code());
			}
			String version = response.header("X-Influxdb-Version", "");
			return version.startsWith("v") ? version.substring(1) : version;
		}
	}

	private void createDatabase() throws IOException {
		int days = retentionDays();
		String query = "CREATE DATABASE \"%s\" WITH DURATION %s".formatted(SOLAR_DATABASE_NAME, days > 0 ? days + "d" : "INF");
		send(request(url("query").build()).post(new FormBody.Builder().add("q", query).build()).build());
	}

	private String findOrganisation() throws IOException {
		JsonNode orgs = send(request(url("api/v2/orgs").addQueryParameter("org", influx.getOrg()).build()).build()).path("orgs");
		for (JsonNode org : orgs) {
			if (influx.getOrg().equals(org.path("name").asText())) {
				return org.path("id").asText();
			}
		}
		throw new RejectedException(404, "organisation not found");
	}

	// Writes and InfluxQL queries reach whichever bucket the default mapping of the database points to
	private void ensureSolarMapping(String orgId) throws IOException {
		List<JsonNode> mappings = new ArrayList<>();
		send(request(url("api/v2/dbrps").addQueryParameter("orgID", orgId).addQueryParameter("db", SOLAR_DATABASE_NAME).build()).build())
				.path("content").forEach(mappings::add);

		for (JsonNode mapping : mappings) {
			if (mapping.path("default").asBoolean() && bucketExists(mapping.path("bucketID").asText())) {
				return;
			}
		}

		// A mapping for autogen that is not the default cannot be created a second time, so promote it
		for (JsonNode mapping : mappings) {
			if (!mapping.path("virtual").asBoolean() && !mapping.path("default").asBoolean()
					&& RETENTION_POLICY.equals(mapping.path("retention_policy").asText())
					&& bucketExists(mapping.path("bucketID").asText())) {
				HttpUrl target = url("api/v2/dbrps").addPathSegment(mapping.path("id").asText()).addQueryParameter("orgID", orgId).build();
				send(request(target).patch(json(Map.of("default", true))).build());
				return;
			}
		}

		String bucketId = findBucket(orgId, UPGRADED_BUCKET_NAME);
		if (bucketId == null) {
			bucketId = findBucket(orgId, SOLAR_DATABASE_NAME);
		}
		if (bucketId == null) {
			bucketId = createBucket(orgId, SOLAR_DATABASE_NAME, (long) retentionDays() * SECONDS_PER_DAY);
		}
		send(request(url("api/v2/dbrps").build()).post(json(Map.of(
				"orgID", orgId,
				"bucketID", bucketId,
				"database", SOLAR_DATABASE_NAME,
				"retention_policy", RETENTION_POLICY,
				"default", true))).build());
		log.info("Created InfluxDB mapping for database {}", SOLAR_DATABASE_NAME);
	}

	private boolean bucketExists(String bucketId) throws IOException {
		try {
			send(request(url("api/v2/buckets").addPathSegment(bucketId).build()).build());
			return true;
		} catch (RejectedException e) {
			if (e.status == 404) {
				return false;
			}
			throw e;
		}
	}

	private String findBucket(String orgId, String name) throws IOException {
		try {
			JsonNode buckets = send(request(url("api/v2/buckets").addQueryParameter("orgID", orgId).addQueryParameter("name", name).build()).build()).path("buckets");
			for (JsonNode bucket : buckets) {
				if (name.equals(bucket.path("name").asText())) {
					return bucket.path("id").asText();
				}
			}
			return null;
		} catch (RejectedException e) {
			if (e.status == 404) {
				return null;
			}
			throw e;
		}
	}

	// A retention of 0 seconds keeps data forever
	private String createBucket(String orgId, String name, long retentionSeconds) throws IOException {
		List<Object> rules = retentionSeconds > 0 ? List.of(Map.of("type", "expire", "everySeconds", retentionSeconds)) : List.of();
		String id = send(request(url("api/v2/buckets").build()).post(json(Map.of("orgID", orgId, "name", name, "retentionRules", rules))).build())
				.path("id").asText();
		log.info("Created InfluxDB bucket {}", name);
		return id;
	}

	private int retentionDays() {
		return influx.getRetentionDays() == null ? DEFAULT_RETENTION_DAYS : influx.getRetentionDays();
	}

	private HttpUrl.Builder url(String path) {
		return HttpUrl.get(influx.getUrl()).newBuilder().addPathSegments(path);
	}

	private Request.Builder request(HttpUrl url) {
		return new Request.Builder().url(url).header("Authorization", "Token " + influx.getToken());
	}

	private RequestBody json(Object body) throws IOException {
		return RequestBody.create(mapper.writeValueAsBytes(body), MediaType.get("application/json"));
	}

	private JsonNode send(Request request) throws IOException {
		try (Response response = client.newCall(request).execute()) {
			String body = response.body() == null ? "" : response.body().string();
			if (!response.isSuccessful()) {
				throw new RejectedException(response.code(), request.method() + " " + request.url().encodedPath() + " returned " + response.code());
			}
			return mapper.readTree(body);
		}
	}

	private static class RejectedException extends IOException {
		private final int status;

		RejectedException(int status, String message) {
			super(message);
			this.status = status;
		}

		boolean isTemporary() {
			return status >= 500 || status == 429;
		}
	}
}
