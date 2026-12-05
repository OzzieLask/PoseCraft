package com.posecraft.relay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.java_websocket.WebSocket;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.extensions.DefaultExtension;
import org.java_websocket.protocols.Protocol;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

/**
 * The PoseCraft relay: forwards each player's pose to the other PoseCraft players near them, on
 * any Minecraft server, without the server needing the mod.
 *
 * <p><b>Protocol</b> (WebSocket; text messages are JSON, poses are binary):
 * <ol>
 *   <li>Relay → client: {@code {"t":"hello","protocol":1,"challenge":"…","auth":true}}</li>
 *   <li>Client tells Mojang it is "joining a server" named by the challenge (the same thing a
 *       Minecraft server does at login), then sends {@code {"t":"login","protocol":1,"name":…,"uuid":…}}.</li>
 *   <li>Relay asks Mojang whether that player really joined with that challenge, then replies
 *       {@code {"t":"welcome","online":N}} or {@code {"t":"error","reason":…}} and closes.</li>
 *   <li>Client sends {@code {"t":"watch","uuids":[…]}}: the players it can currently see.</li>
 *   <li>Client sends poses as binary {@code [1][pose]} and {@code [2]} when it stops performing.
 *       The relay forwards {@code [1][uuid][pose]} / {@code [2][uuid]} to each player who watches
 *       the sender <i>and</i> is watched by the sender, so you only receive poses from players
 *       who are actually near you, and nobody can follow a player from across the world.</li>
 * </ol>
 * The relay never sees camera images: only joint angles.
 */
public final class Relay extends WebSocketServer {
	static final int PROTOCOL = 1;
	private static final int DEFAULT_PORT = 25580;
	private static final int MAX_FRAME_BYTES = 16 * 1024;
	private static final int MAX_POSE_BYTES = 256;
	private static final int MAX_WATCH = 256;
	private static final int MAX_CONNECTIONS = 500;
	/** Poses per second a client may send (it sends ~20); extra ones are dropped. */
	private static final double POSE_RATE = 40;
	private static final long LOGIN_TIMEOUT_MS = 15_000;
	private static final String DISCOVERY_URL = "https://discovery.minecraftservices.com/minecraft/client";
	private static final String DEFAULT_VERIFY_URL = "https://sessionserver.mojang.com/session/minecraft/hasJoined";

	private final boolean verifyAccounts;
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
	private final SecureRandom random = new SecureRandom();
	private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "relay-timer");
		t.setDaemon(true);
		return t;
	});
	private volatile String verifyUrl = DEFAULT_VERIFY_URL;

	// All state below is guarded by "this".
	private final Map<UUID, Session> players = new HashMap<>();

	/** One connected client. */
	private static final class Session {
		final WebSocket conn;
		final String challenge;
		final long openedAt = System.currentTimeMillis();
		UUID uuid;
		String name;
		boolean loginSent, authed, closed;
		Set<UUID> watching = Set.of();
		boolean performing;
		double tokens = POSE_RATE;
		long lastRefill = System.nanoTime();

		Session(WebSocket conn, String challenge) {
			this.conn = conn;
			this.challenge = challenge;
		}

		boolean takeToken() {
			long now = System.nanoTime();
			tokens = Math.min(POSE_RATE, tokens + (now - lastRefill) / 1e9 * POSE_RATE);
			lastRefill = now;
			if (tokens < 1) return false;
			tokens -= 1;
			return true;
		}
	}

	Relay(InetSocketAddress address, boolean verifyAccounts) {
		super(address, List.of(new Draft_6455(List.of(new DefaultExtension()), List.of(new Protocol("")), MAX_FRAME_BYTES)));
		this.verifyAccounts = verifyAccounts;
		setConnectionLostTimeout(30);
		setReuseAddr(true);
	}

	public static void main(String[] args) throws Exception {
		int port = DEFAULT_PORT;
		String bind = "0.0.0.0";
		boolean offline = false;
		for (int i = 0; i < args.length; i++) {
			switch (args[i]) {
				case "--port" -> port = Integer.parseInt(args[++i]);
				case "--bind" -> bind = args[++i];
				case "--offline" -> offline = true;
				case "--help", "-h" -> {
					System.out.println("Usage: java -jar posecraft-relay.jar [--port " + DEFAULT_PORT + "] [--bind 0.0.0.0] [--offline]");
					System.out.println("  --offline  skip Mojang account checks (local testing with dev accounts only!)");
					return;
				}
				default -> {
					System.err.println("Unknown option " + args[i] + " (try --help)");
					System.exit(2);
				}
			}
		}
		Relay relay = new Relay(new InetSocketAddress(bind, port), !offline);
		if (offline) {
			log("WARNING: --offline: accounts are NOT verified. Anyone can claim any name. Use only for local testing.");
		} else {
			relay.discoverVerifyUrl();
		}
		Runtime.getRuntime().addShutdownHook(new Thread(() -> {
			try {
				relay.stop(1000);
			} catch (InterruptedException ignored) {
			}
		}));
		relay.start();
	}

	@Override
	public void onStart() {
		log("PoseCraft relay listening on port " + getPort() + (verifyAccounts ? "" : " (offline mode)") + ". Press Ctrl+C to stop.");
		timer.scheduleAtFixedRate(this::housekeeping, 5, 5, TimeUnit.SECONDS);
	}

	@Override
	public void onOpen(WebSocket conn, ClientHandshake handshake) {
		synchronized (this) {
			if (getConnections().size() > MAX_CONNECTIONS) {
				sendError(conn, "full");
				return;
			}
		}
		byte[] bytes = new byte[16];
		random.nextBytes(bytes);
		Session s = new Session(conn, HexFormat.of().formatHex(bytes));
		conn.setAttachment(s);
		JsonObject hello = new JsonObject();
		hello.addProperty("t", "hello");
		hello.addProperty("protocol", PROTOCOL);
		hello.addProperty("challenge", s.challenge);
		hello.addProperty("auth", verifyAccounts);
		conn.send(hello.toString());
	}

	@Override
	public void onClose(WebSocket conn, int code, String reason, boolean remote) {
		Session s = conn.getAttachment();
		if (s == null) return;
		synchronized (this) {
			s.closed = true;
			if (s.authed && players.get(s.uuid) == s) {
				players.remove(s.uuid);
				if (s.performing) forward(s, new byte[] {2});
				log(s.name + " left (" + players.size() + " online)");
			}
		}
	}

	@Override
	public void onError(WebSocket conn, Exception ex) {
		if (conn == null) {
			log("Relay error: " + ex);
			if (ex instanceof java.net.BindException) {
				log("Is another relay (or program) already using port " + getPort() + "?");
				System.exit(1);
			}
		}
	}

	@Override
	public void onMessage(WebSocket conn, String message) {
		Session s = conn.getAttachment();
		if (s == null) return;
		JsonObject json;
		try {
			json = JsonParser.parseString(message).getAsJsonObject();
		} catch (RuntimeException e) {
			conn.close(1003, "bad message");
			return;
		}
		String type = json.has("t") ? json.get("t").getAsString() : "";
		switch (type) {
			case "login" -> onLogin(s, json);
			case "watch" -> onWatch(s, json);
			default -> { } // unknown messages are ignored (newer clients)
		}
	}

	private void onLogin(Session s, JsonObject json) {
		UUID uuid;
		String name;
		synchronized (this) {
			if (s.loginSent) return;
			s.loginSent = true;
		}
		try {
			int protocol = json.get("protocol").getAsInt();
			if (protocol != PROTOCOL) {
				sendError(s.conn, protocol > PROTOCOL ? "relay_outdated" : "client_outdated");
				return;
			}
			uuid = UUID.fromString(json.get("uuid").getAsString());
			name = json.get("name").getAsString();
			if (!name.matches("[A-Za-z0-9_]{1,16}")) throw new IllegalArgumentException("bad name");
		} catch (RuntimeException e) {
			sendError(s.conn, "bad_login");
			return;
		}
		if (!verifyAccounts) {
			admit(s, uuid, name);
			return;
		}
		String url = verifyUrl + "?username=" + URLEncoder.encode(name, StandardCharsets.UTF_8)
				+ "&serverId=" + URLEncoder.encode(s.challenge, StandardCharsets.UTF_8);
		HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build();
		http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).whenComplete((response, error) -> {
			if (error != null) {
				log("Could not reach Mojang to verify " + name + ": " + error.getMessage());
				sendError(s.conn, "auth_unavailable");
				return;
			}
			if (response.statusCode() != 200 || response.body().isBlank()) {
				log("Rejected " + name + ": Mojang did not confirm the account");
				sendError(s.conn, "auth_failed");
				return;
			}
			try {
				JsonObject profile = JsonParser.parseString(response.body()).getAsJsonObject();
				UUID real = parseUndashed(profile.get("id").getAsString());
				String realName = profile.get("name").getAsString();
				if (!real.equals(uuid)) {
					sendError(s.conn, "auth_failed");
					return;
				}
				admit(s, real, realName);
			} catch (RuntimeException e) {
				sendError(s.conn, "auth_failed");
			}
		});
	}

	private void admit(Session s, UUID uuid, String name) {
		int online;
		synchronized (this) {
			if (s.closed) return;
			Session old = players.put(uuid, s);
			if (old != null && old != s) {
				old.authed = false; // its close mustn't remove the new session
				sendError(old.conn, "duplicate");
			}
			s.uuid = uuid;
			s.name = name;
			s.authed = true;
			online = players.size();
		}
		JsonObject welcome = new JsonObject();
		welcome.addProperty("t", "welcome");
		welcome.addProperty("online", online);
		s.conn.send(welcome.toString());
		log(name + " joined (" + online + " online)");
	}

	private void onWatch(Session s, JsonObject json) {
		Set<UUID> watching = new HashSet<>();
		try {
			JsonArray array = json.getAsJsonArray("uuids");
			for (JsonElement e : array) {
				if (watching.size() >= MAX_WATCH) break;
				watching.add(UUID.fromString(e.getAsString()));
			}
		} catch (RuntimeException e) {
			s.conn.close(1003, "bad watch list");
			return;
		}
		synchronized (this) {
			if (!s.authed) return;
			s.watching = watching;
		}
	}

	@Override
	public void onMessage(WebSocket conn, ByteBuffer message) {
		Session s = conn.getAttachment();
		if (s == null || message.remaining() < 1 || message.remaining() > MAX_POSE_BYTES) return;
		byte type = message.get(message.position());
		synchronized (this) {
			if (!s.authed) return;
			if (type == 1) {
				if (!s.takeToken()) return;
				s.performing = true;
			} else if (type == 2) {
				if (!s.performing) return;
				s.performing = false;
			} else {
				return;
			}
			byte[] payload = new byte[message.remaining()];
			message.get(payload);
			forward(s, payload);
		}
	}

	/** Sends {@code [type][sender uuid][rest of payload]} to everyone near the sender. Holds the lock. */
	private void forward(Session from, byte[] payload) {
		ByteBuffer out = null;
		for (UUID id : from.watching) {
			Session to = players.get(id);
			if (to == null || to == from || !to.watching.contains(from.uuid) || !to.conn.isOpen()) continue;
			if (out == null) {
				out = ByteBuffer.allocate(payload.length + 16);
				out.put(payload[0]);
				out.putLong(from.uuid.getMostSignificantBits()).putLong(from.uuid.getLeastSignificantBits());
				out.put(payload, 1, payload.length - 1);
			}
			to.conn.send(out.duplicate().flip());
		}
	}

	private void housekeeping() {
		long now = System.currentTimeMillis();
		for (WebSocket conn : getConnections()) {
			Session s = conn.getAttachment();
			synchronized (this) {
				if (s != null && !s.authed && !s.closed && now - s.openedAt > LOGIN_TIMEOUT_MS) conn.close(1008, "login timeout");
			}
		}
	}

	private void sendError(WebSocket conn, String reason) {
		JsonObject error = new JsonObject();
		error.addProperty("t", "error");
		error.addProperty("reason", reason);
		if (conn.isOpen()) {
			conn.send(error.toString());
			conn.close(1008, reason);
		}
	}

	/** Mojang's account-check address, as listed by Minecraft's service discovery (falls back to the known one). */
	private void discoverVerifyUrl() {
		try {
			HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(DISCOVERY_URL))
					.timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
			String uri = JsonParser.parseString(response.body()).getAsJsonObject()
					.getAsJsonObject("discovery").getAsJsonObject("session")
					.getAsJsonObject("endpoints").getAsJsonObject("verify").get("uri").getAsString();
			if (uri.startsWith("https://")) verifyUrl = uri;
		} catch (Exception e) {
			log("Service discovery failed (" + e.getMessage() + "); using " + DEFAULT_VERIFY_URL);
		}
	}

	private static UUID parseUndashed(String id) {
		if (id.length() == 32) {
			id = id.substring(0, 8) + "-" + id.substring(8, 12) + "-" + id.substring(12, 16) + "-" + id.substring(16, 20) + "-" + id.substring(20);
		}
		return UUID.fromString(id);
	}

	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

	static void log(String message) {
		System.out.println("[" + LocalTime.now().format(TIME) + "] " + message);
	}
}
