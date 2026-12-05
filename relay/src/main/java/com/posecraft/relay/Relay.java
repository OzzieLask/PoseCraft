package com.posecraft.relay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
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
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The PoseCraft relay: forwards each player's pose to the other PoseCraft players near them, on
 * any Minecraft server, without the server needing the mod.
 *
 * <p><b>Connection</b>: plain TCP that opens with a Minecraft handshake, then frames (see
 * {@link Wire}). This passes through playit.gg "Minecraft Java" tunnels and port forwarding alike.
 *
 * <p><b>Protocol</b> (text frames are JSON, poses are binary frames):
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
public final class Relay {
	static final int PROTOCOL = 1;
	private static final int DEFAULT_PORT = 25580;
	private static final int MAX_POSE_BYTES = 256;
	private static final int MAX_WATCH = 256;
	private static final int MAX_CONNECTIONS = 500;
	/** Poses per second a client may send (it sends ~20); extra ones are dropped. */
	private static final double POSE_RATE = 40;
	private static final int LOGIN_TIMEOUT_MS = 15_000;
	/** A connection that sends nothing (not even a keepalive) for this long is dropped. */
	private static final int IDLE_TIMEOUT_MS = 60_000;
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
	private final Set<Session> sessions = ConcurrentHashMap.newKeySet();

	// Guarded by "this".
	private final Map<UUID, Session> players = new HashMap<>();

	/** One connected client. */
	private static final class Session {
		private static final byte[] CLOSE = new byte[0];

		final Socket socket;
		final String challenge;
		final long openedAt = System.currentTimeMillis();
		private final BlockingQueue<byte[]> outbox = new ArrayBlockingQueue<>(512);
		volatile boolean closed;
		// Guarded by the relay's lock.
		UUID uuid;
		String name;
		boolean loginSent, authed;
		Set<UUID> watching = Set.of();
		boolean performing;
		double tokens = POSE_RATE;
		long lastRefill = System.nanoTime();

		Session(Socket socket, String challenge) {
			this.socket = socket;
			this.challenge = challenge;
			Thread.ofVirtual().name("relay-writer").start(this::writeLoop);
		}

		void sendText(String json) {
			send(Wire.frame(Wire.TEXT, json.getBytes(StandardCharsets.UTF_8)));
		}

		/** Queues a frame. A client too slow to keep up is disconnected rather than buffered forever. */
		void send(byte[] frame) {
			if (closed) return;
			if (!outbox.offer(frame)) close();
		}

		/** Sends what's queued, then closes. */
		void closeAfterSending() {
			if (!outbox.offer(CLOSE)) close();
		}

		void close() {
			closed = true;
			try {
				socket.close();
			} catch (IOException ignored) {
			}
		}

		private void writeLoop() {
			try (OutputStream out = new BufferedOutputStream(socket.getOutputStream())) {
				while (!closed) {
					byte[] frame = outbox.poll(30, TimeUnit.SECONDS);
					if (frame == null) continue;
					if (frame == CLOSE) break;
					out.write(frame);
					if (outbox.isEmpty()) out.flush();
				}
				out.flush();
			} catch (IOException | InterruptedException ignored) {
			} finally {
				close();
			}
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

	Relay(boolean verifyAccounts) {
		this.verifyAccounts = verifyAccounts;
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
		Relay relay = new Relay(!offline);
		if (offline) {
			log("WARNING: --offline: accounts are NOT verified. Anyone can claim any name. Use only for local testing.");
		} else {
			relay.discoverVerifyUrl();
		}
		relay.run(new InetSocketAddress(bind, port));
	}

	private void run(InetSocketAddress address) throws IOException {
		ServerSocket server = new ServerSocket();
		server.setReuseAddress(true);
		try {
			server.bind(address, 64);
		} catch (BindException e) {
			log("Can't use port " + address.getPort() + ": is another relay (or program) already using it?");
			System.exit(1);
		}
		log("PoseCraft relay listening on port " + address.getPort() + (verifyAccounts ? "" : " (offline mode)") + ". Press Ctrl+C to stop.");
		timer.scheduleAtFixedRate(this::housekeeping, 15, 15, TimeUnit.SECONDS);
		while (true) {
			Socket socket = server.accept();
			Thread.ofVirtual().name("relay-reader").start(() -> serve(socket));
		}
	}

	/** Reads one client's connection until it ends. */
	private void serve(Socket socket) {
		Session s = null;
		try {
			socket.setTcpNoDelay(true);
			socket.setSoTimeout(LOGIN_TIMEOUT_MS);
			InputStream in = new BufferedInputStream(socket.getInputStream());
			Wire.skipProxyHeader(in);
			Wire.readHandshake(in);

			byte[] bytes = new byte[16];
			random.nextBytes(bytes);
			s = new Session(socket, HexFormat.of().formatHex(bytes));
			if (sessions.size() >= MAX_CONNECTIONS) {
				sendError(s, "full");
				return;
			}
			sessions.add(s);
			JsonObject hello = new JsonObject();
			hello.addProperty("t", "hello");
			hello.addProperty("protocol", PROTOCOL);
			hello.addProperty("challenge", s.challenge);
			hello.addProperty("auth", verifyAccounts);
			s.sendText(hello.toString());

			while (!s.closed) {
				Wire.Frame frame = Wire.readFrame(in);
				switch (frame.kind()) {
					case Wire.TEXT -> onText(s, new String(frame.payload(), StandardCharsets.UTF_8));
					case Wire.BINARY -> onBinary(s, frame.payload());
					default -> { } // keepalive / unknown
				}
			}
		} catch (SocketTimeoutException e) {
			// idle or never logged in
		} catch (IOException e) {
			// disconnected, or not a PoseCraft client
			if (s == null) logRejected(e);
		} finally {
			if (s != null) onClose(s);
			else {
				try {
					socket.close();
				} catch (IOException ignored) {
				}
			}
		}
	}

	private volatile long lastRejectLog;

	/** Notes a connection that wasn't a PoseCraft client (at most once a minute, to keep the log readable). */
	private void logRejected(Exception e) {
		long now = System.currentTimeMillis();
		if (now - lastRejectLog < 60_000) return;
		lastRejectLog = now;
		log("Ignored a connection that wasn't a PoseCraft client (" + e.getMessage() + ")");
	}

	private void onClose(Session s) {
		s.close();
		sessions.remove(s);
		synchronized (this) {
			if (s.authed && players.get(s.uuid) == s) {
				players.remove(s.uuid);
				if (s.performing) forward(s, new byte[] {2});
				log(s.name + " left (" + players.size() + " online)");
			}
		}
	}

	private void onText(Session s, String message) {
		JsonObject json;
		try {
			json = JsonParser.parseString(message).getAsJsonObject();
		} catch (RuntimeException e) {
			s.closeAfterSending();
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
				sendError(s, protocol > PROTOCOL ? "relay_outdated" : "client_outdated");
				return;
			}
			uuid = UUID.fromString(json.get("uuid").getAsString());
			name = json.get("name").getAsString();
			if (!name.matches("[A-Za-z0-9_]{1,16}")) throw new IllegalArgumentException("bad name");
		} catch (RuntimeException e) {
			sendError(s, "bad_login");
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
				sendError(s, "auth_unavailable");
				return;
			}
			if (response.statusCode() != 200 || response.body().isBlank()) {
				log("Rejected " + name + ": Mojang did not confirm the account");
				sendError(s, "auth_failed");
				return;
			}
			try {
				JsonObject profile = JsonParser.parseString(response.body()).getAsJsonObject();
				UUID real = parseUndashed(profile.get("id").getAsString());
				String realName = profile.get("name").getAsString();
				if (!real.equals(uuid)) {
					sendError(s, "auth_failed");
					return;
				}
				admit(s, real, realName);
			} catch (RuntimeException e) {
				sendError(s, "auth_failed");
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
				sendError(old, "duplicate");
			}
			s.uuid = uuid;
			s.name = name;
			s.authed = true;
			online = players.size();
		}
		try {
			s.socket.setSoTimeout(IDLE_TIMEOUT_MS);
		} catch (IOException ignored) {
		}
		JsonObject welcome = new JsonObject();
		welcome.addProperty("t", "welcome");
		welcome.addProperty("online", online);
		s.sendText(welcome.toString());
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
			s.close();
			return;
		}
		synchronized (this) {
			if (!s.authed) return;
			s.watching = watching;
		}
	}

	private void onBinary(Session s, byte[] payload) {
		if (payload.length < 1 || payload.length > MAX_POSE_BYTES) return;
		byte type = payload[0];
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
			forward(s, payload);
		}
	}

	/** Sends {@code [type][sender uuid][rest of payload]} to everyone near the sender. Holds the lock. */
	private void forward(Session from, byte[] payload) {
		byte[] frame = null;
		for (UUID id : from.watching) {
			Session to = players.get(id);
			if (to == null || to == from || to.closed || !to.watching.contains(from.uuid)) continue;
			if (frame == null) {
				ByteBuffer out = ByteBuffer.allocate(payload.length + 16);
				out.put(payload[0]);
				out.putLong(from.uuid.getMostSignificantBits()).putLong(from.uuid.getLeastSignificantBits());
				out.put(payload, 1, payload.length - 1);
				frame = Wire.frame(Wire.BINARY, out.array());
			}
			to.send(frame);
		}
	}

	/** Drops connections that never logged in, and keeps idle ones alive through tunnels. */
	private void housekeeping() {
		long now = System.currentTimeMillis();
		byte[] keepalive = Wire.frame(Wire.KEEPALIVE, new byte[0]);
		for (Session s : sessions) {
			boolean authed;
			synchronized (this) {
				authed = s.authed;
			}
			if (!authed && now - s.openedAt > LOGIN_TIMEOUT_MS) s.close();
			else s.send(keepalive);
		}
	}

	private void sendError(Session s, String reason) {
		JsonObject error = new JsonObject();
		error.addProperty("t", "error");
		error.addProperty("reason", reason);
		s.sendText(error.toString());
		s.closeAfterSending();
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
