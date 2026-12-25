package io.github.duzzl.flashbackmcp.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.duzzl.flashbackmcp.config.FlashbackMcpConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The mod's service on top of the shared server: identity, server_info and the advertised core tools over HTTP. */
class McpServiceTest {
	private final HttpClient http = HttpClient.newHttpClient();
	private McpService service;

	@BeforeEach
	void start() throws Exception {
		service = new McpService(new FlashbackMcpConfig(), 0, Map.of("flashbackmcp", "0.1.0-test", "minecraft", "26.4"));
		service.start();
	}

	@AfterEach
	void stop() {
		service.close();
	}

	private HttpResponse<String> post(String body, String... headers) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(service.endpointUrl()))
				.header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream");
		if (headers.length > 0) {
			request.headers(headers);
		}
		return http.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
	}

	private JsonObject result(String body) throws Exception {
		HttpResponse<String> response = post(body);
		assertEquals(200, response.statusCode(), response.body());
		return JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonObject("result");
	}

	@Test
	void initializeNamesTheMod() throws Exception {
		JsonObject result = result("""
				{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},\
				"clientInfo":{"name":"test","version":"1"}}}
				""");
		assertEquals("flashback-mcp", result.getAsJsonObject("serverInfo").get("name").getAsString());
		assertTrue(result.get("instructions").getAsString().contains("Flashback MCP controls"));
	}

	@Test
	void serverInfoReportsVersionsEndpointAndControlMode() throws Exception {
		JsonObject result = result("""
				{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"server_info","arguments":{}}}
				""");
		assertFalse(result.has("structuredContent"), "structuredContent is off by default");
		JsonObject info = JsonParser.parseString(result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString()).getAsJsonObject();
		assertEquals("0.1.0-test", info.get("flashbackmcp_version").getAsString());
		assertEquals(service.endpointUrl(), info.get("endpoint").getAsString());
		assertEquals("confirm_brief", info.get("control_mode").getAsString());
	}

	@Test
	void standardProfileHidesTheTestJob() {
		assertTrue(service.registry().tool("job_status").isPresent());
		assertFalse(service.registry().tool("test_job").isPresent());
	}

	@Test
	void foreignOriginsAreRefused() throws Exception {
		assertEquals(403, post("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}", "Origin", "https://example.com").statusCode());
	}
}
