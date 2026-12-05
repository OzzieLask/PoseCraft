package com.posecraft.client.net;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.posecraft.PoseCraft;
import com.posecraft.client.MocapState;
import com.posecraft.client.PoseCraftConfig;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;

/**
 * Connection to the PoseCraft relay, which passes poses between PoseCraft players on any server
 * (see the relay's {@code Relay} class for the protocol). Connects while you are in a multiplayer
 * world (or a singleplayer world opened to LAN), sends your pose while you perform, and stores
 * what nearby players send in {@link RemotePoses}.
 *
 * <p>Threads: {@link #tick} runs on the render thread and owns the connection state. The
 * WebSocket's callbacks run on HTTP-client threads; they hand events to the render thread through
 * a queue, except incoming poses, which go straight to {@link RemotePoses} (thread-safe).
 */
public final class RelayClient {
	static final int PROTOCOL = 1;
	private static final long FIRST_RETRY_NANOS = 10_000_000_000L;
	private static final long MAX_RETRY_NANOS = 120_000_000_000L;
	private static final long RECONNECT_NANOS = 5_000_000_000L;
	/** Players further than this aren't asked for (they're barely visible anyway). */
	private static final double WATCH_RANGE = 96;
	private static final int MAX_WATCH = 200;

	public enum Status { OFF, CONNECTING, CONNECTED, OFFLINE, REJECTED }

	private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

	private static volatile Status status = Status.OFF;
	private static volatile int onlineCount;
	private static volatile String rejectReason;

	// Render thread only.
	private static Connection conn;
	private static long nextAttemptNanos;
	private static long retryNanos = FIRST_RETRY_NANOS;
	/** "Offline" was announced in chat; announce when it comes back. Reset per world. */
	private static boolean offlineAnnounced;
	/** Rejected for good (wrong version, account check failed): don't retry until settings change or a new world. */
	private static boolean givenUp;
	private static boolean wasInWorld;
	private static boolean sentPose;
	private static int ticks;
	private static List<UUID> lastWatch;

	private RelayClient() {}

	public static Status status() { return status; }

	public static int onlineCount() { return onlineCount; }

	/** Translation key suffix of the last rejection, or null. */
	public static String rejectReason() { return rejectReason; }

	/** Drop the connection and connect again (e.g. the relay address changed). Render thread. */
	public static void reconnect() {
		disconnect();
		givenUp = false;
		offlineAnnounced = false;
		retryNanos = FIRST_RETRY_NANOS;
		nextAttemptNanos = 0;
	}

	/** Once per client tick (20 Hz) on the render thread. */
	public static void tick(Minecraft mc) {
		boolean inWorld = mc.level != null && mc.player != null;
		if (!inWorld) {
			if (wasInWorld) reconnect(); // fresh start (and fresh notices) for the next world
			wasInWorld = false;
			status = Status.OFF;
			return;
		}
		wasInWorld = true;

		PoseCraftConfig config = PoseCraftConfig.get();
		boolean multiplayer = !mc.hasSingleplayerServer() || mc.getSingleplayerServer().isPublished();
		if (!config.sharePoses || !multiplayer) {
			if (conn != null) disconnect();
			status = Status.OFF;
			return;
		}

		Connection c = conn;
		if (c == null) {
			if (!givenUp && System.nanoTime() >= nextAttemptNanos) connect(mc, config.relayUri());
			return;
		}
		for (Runnable event; (event = c.events.poll()) != null; ) event.run();
		if (conn != c || !c.ready) return;

		// Who we can see: the relay only passes poses between players who can see each other.
		if (ticks++ % 10 == 0) {
			List<UUID> watch = mc.level.players().stream()
					.filter(p -> p != mc.player && p.distanceToSqr(mc.player) < WATCH_RANGE * WATCH_RANGE)
					.map(Entity::getUUID).sorted().limit(MAX_WATCH).toList();
			if (!watch.equals(lastWatch)) {
				lastWatch = watch;
				PoseCraft.LOGGER.info("Pose relay: {} PoseCraft-eligible players nearby", watch.size());
				JsonObject json = new JsonObject();
				json.addProperty("t", "watch");
				JsonArray ids = new JsonArray();
				for (UUID id : watch) ids.add(id.toString());
				json.add("uuids", ids);
				c.sendText(json.toString());
			}
		}

		if (MocapState.isShowing()) {
			ByteBuffer packet = ByteBuffer.allocate(64);
			packet.put((byte) 1);
			PoseCodec.encode(MocapState.latest(), config.exaggeration, packet);
			if (c.trySendBinary(packet.flip())) sentPose = true; // a slow link drops poses rather than queueing them
		} else if (sentPose) {
			c.sendBinary(ByteBuffer.wrap(new byte[] {2}));
			sentPose = false;
		}
	}

	private static void connect(Minecraft mc, URI uri) {
		if (uri == null) {
			fail("bad_address", true);
			return;
		}
		Connection c = new Connection(uri, mc.getUser(), mc.player.getUUID());
		conn = c;
		status = Status.CONNECTING;
		sentPose = false;
		lastWatch = null;
		PoseCraft.LOGGER.info("Connecting to pose relay {}", uri);
		HTTP.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5)).buildAsync(uri, c)
				.whenComplete((ws, error) -> {
					if (error != null) c.events.add(() -> lost(c, error));
				});
	}

	private static void disconnect() {
		Connection c = conn;
		conn = null;
		if (c != null) c.close();
		RemotePoses.clear();
		sentPose = false;
		if (status != Status.REJECTED) status = Status.OFF;
	}

	/** The connection failed or dropped: retry later, and say so in chat the first time. */
	private static void lost(Connection c, Throwable error) {
		if (conn != c) return;
		boolean wasReady = c.ready;
		conn = null;
		c.close();
		RemotePoses.clear();
		status = Status.OFFLINE;
		PoseCraft.LOGGER.info("Pose relay {}: {}", wasReady ? "connection lost" : "unreachable",
				error == null ? "closed" : String.valueOf(error.getMessage()));
		if (wasReady) {
			retryNanos = FIRST_RETRY_NANOS;
			nextAttemptNanos = System.nanoTime() + RECONNECT_NANOS;
		} else {
			nextAttemptNanos = System.nanoTime() + retryNanos;
			retryNanos = Math.min(MAX_RETRY_NANOS, retryNanos * 2);
		}
		if (!offlineAnnounced && !wasReady) {
			offlineAnnounced = true;
			PoseCraftConfig config = PoseCraftConfig.get();
			if (config.usesDefaultRelay()) {
				chat(Component.translatable("posecraft.relay.offline.demo").withStyle(ChatFormatting.YELLOW));
			} else {
				chat(Component.translatable("posecraft.relay.offline.custom", String.valueOf(c.uri)).withStyle(ChatFormatting.YELLOW));
			}
		}
	}

	private static void welcome(Connection c, int online) {
		if (conn != c) return;
		c.ready = true;
		status = Status.CONNECTED;
		rejectReason = null;
		onlineCount = online;
		retryNanos = FIRST_RETRY_NANOS;
		PoseCraft.LOGGER.info("Connected to pose relay ({} online)", online);
		if (offlineAnnounced) {
			offlineAnnounced = false;
			chat(Component.translatable("posecraft.relay.connected").withStyle(ChatFormatting.GREEN));
		}
	}

	/** The relay turned us away. Permanent reasons stop retrying until something changes. */
	private static void rejected(Connection c, String reason) {
		if (conn != c) return;
		conn = null;
		c.close();
		RemotePoses.clear();
		boolean permanent = switch (reason) {
			case "auth_unavailable", "full" -> false;
			default -> true;
		};
		PoseCraft.LOGGER.warn("Pose relay refused the connection: {}", reason);
		fail(reason, permanent);
	}

	private static void fail(String reason, boolean permanent) {
		status = permanent ? Status.REJECTED : Status.OFFLINE;
		rejectReason = reason;
		if (permanent) {
			givenUp = true;
		} else {
			nextAttemptNanos = System.nanoTime() + retryNanos;
			retryNanos = Math.min(MAX_RETRY_NANOS, retryNanos * 2);
		}
		String key = "posecraft.relay.error." + switch (reason) {
			case "auth_failed", "auth_unavailable", "client_outdated", "relay_outdated", "duplicate", "full", "bad_address" -> reason;
			default -> "other";
		};
		if (!offlineAnnounced) {
			offlineAnnounced = true;
			chat(Component.translatable(key).withStyle(ChatFormatting.YELLOW));
		}
	}

	private static void chat(Component message) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null) mc.player.sendSystemMessage(message);
	}

	/** One WebSocket connection attempt and its session. */
	private static final class Connection implements WebSocket.Listener {
		final URI uri;
		private final User user;
		/** Our UUID in this world. Same as the account's on normal servers; differs on offline-mode ones. */
		private final UUID worldId;
		final Queue<Runnable> events = new ConcurrentLinkedQueue<>();
		/** Logged in and welcomed (render thread). */
		boolean ready;
		private volatile WebSocket ws;
		private volatile boolean closed;
		private CompletableFuture<?> sending = CompletableFuture.completedFuture(null);
		private final StringBuilder text = new StringBuilder();
		private ByteBuffer binary = ByteBuffer.allocate(512);

		Connection(URI uri, User user, UUID worldId) {
			this.uri = uri;
			this.user = user;
			this.worldId = worldId;
		}

		void close() {
			closed = true;
			WebSocket w = ws;
			if (w != null) w.sendClose(WebSocket.NORMAL_CLOSURE, "bye").exceptionally(e -> null);
		}

		/** Java's WebSocket allows one send at a time, so sends are chained. */
		synchronized void sendText(String message) {
			WebSocket w = ws;
			if (w == null || closed) return;
			sending = sending.handle((x, e) -> null).thenCompose(x -> w.sendText(message, true));
		}

		synchronized void sendBinary(ByteBuffer data) {
			WebSocket w = ws;
			if (w == null || closed) return;
			sending = sending.handle((x, e) -> null).thenCompose(x -> w.sendBinary(data, true));
		}

		/** Sends only if nothing is still waiting to go out. */
		synchronized boolean trySendBinary(ByteBuffer data) {
			WebSocket w = ws;
			if (w == null || closed || !sending.isDone()) return false;
			sending = w.sendBinary(data, true);
			return true;
		}

		@Override
		public void onOpen(WebSocket webSocket) {
			ws = webSocket;
			webSocket.request(1);
		}

		@Override
		public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
			if (text.length() + data.length() > 16_384) {
				webSocket.abort();
				return null;
			}
			text.append(data);
			if (last) {
				String message = text.toString();
				text.setLength(0);
				try {
					handle(JsonParser.parseString(message).getAsJsonObject());
				} catch (RuntimeException e) {
					PoseCraft.LOGGER.warn("Bad message from pose relay", e);
				}
			}
			webSocket.request(1);
			return null;
		}

		private void handle(JsonObject json) {
			switch (json.get("t").getAsString()) {
				case "hello" -> {
					String challenge = json.get("challenge").getAsString();
					boolean auth = json.get("auth").getAsBoolean();
					// Logging in with Mojang is a blocking web request: do it off the HTTP threads.
					Thread login = new Thread(() -> login(challenge, auth), "PoseCraft-RelayLogin");
					login.setDaemon(true);
					login.start();
				}
				case "welcome" -> {
					int online = json.has("online") ? json.get("online").getAsInt() : 0;
					events.add(() -> welcome(this, online));
				}
				case "error" -> {
					String reason = json.get("reason").getAsString();
					events.add(() -> rejected(this, reason));
				}
				default -> { }
			}
		}

		/** Proves who we are the way a Minecraft server login does: tell Mojang we're joining "challenge". */
		private void login(String challenge, boolean auth) {
			if (auth) {
				try {
					Minecraft.getInstance().services().sessionService().joinServer(user.getProfileId(), user.getAccessToken(), challenge);
				} catch (Exception e) {
					PoseCraft.LOGGER.warn("Could not log in to the pose relay: {}", e.getMessage());
					events.add(() -> rejected(this, "auth_failed"));
					return;
				}
			}
			JsonObject login = new JsonObject();
			login.addProperty("t", "login");
			login.addProperty("protocol", PROTOCOL);
			login.addProperty("name", user.getName());
			// A relay that checks accounts needs the real account id. One that doesn't (local testing)
			// gets the id other players in this world see us by, which differs on offline-mode servers.
			login.addProperty("uuid", (auth ? user.getProfileId() : worldId).toString());
			sendText(login.toString());
		}

		@Override
		public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
			if (binary.remaining() < data.remaining()) {
				webSocket.abort(); // far bigger than any pose
				return null;
			}
			binary.put(data);
			if (last) {
				binary.flip();
				receive(binary);
				binary.clear();
			}
			webSocket.request(1);
			return null;
		}

		/** {@code [1][uuid][pose]} or {@code [2][uuid]} from another player. */
		private void receive(ByteBuffer in) {
			if (closed || in.remaining() < 17) return;
			byte type = in.get();
			UUID player = new UUID(in.getLong(), in.getLong());
			if (type == 1) {
				PoseCodec.Decoded pose = PoseCodec.decode(in);
				if (pose != null) RemotePoses.put(player, pose);
			} else if (type == 2) {
				RemotePoses.stop(player);
			}
		}

		@Override
		public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
			events.add(() -> lost(this, null));
			return null;
		}

		@Override
		public void onError(WebSocket webSocket, Throwable error) {
			events.add(() -> lost(this, error));
		}
	}
}
