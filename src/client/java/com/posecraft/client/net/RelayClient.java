package com.posecraft.client.net;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.posecraft.PoseCraft;
import com.posecraft.client.MocapState;
import com.posecraft.client.PoseCraftConfig;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.multiplayer.resolver.ServerNameResolver;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;

/**
 * Connection to the PoseCraft relay, which passes poses between PoseCraft players on any server
 * (see the relay's {@code Relay} class for the protocol, {@link RelayWire} for the byte format). Connects while you are in a multiplayer
 * world (or a singleplayer world opened to LAN), sends your pose while you perform, and stores
 * what nearby players send in {@link RemotePoses}.
 *
 * <p>Threads: {@link #tick} runs on the render thread and owns the connection state. Each
 * connection has its own reading and writing threads; they hand events to the render thread
 * through a queue, except incoming poses, which go straight to {@link RemotePoses} (thread-safe).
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
			if (!givenUp && System.nanoTime() >= nextAttemptNanos) connect(mc, config.relayTarget());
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
			ByteBuffer packet = ByteBuffer.allocate(128);
			packet.put((byte) 1);
			PoseCodec.encode(MocapState.latest(), config.exaggeration, packet);
			byte[] bytes = java.util.Arrays.copyOf(packet.array(), packet.position());
			if (c.trySendBinary(bytes)) sentPose = true;
		} else if (sentPose) {
			c.sendBinary(new byte[] {2});
			sentPose = false;
		}
	}

	private static void connect(Minecraft mc, ServerAddress target) {
		if (target == null) {
			fail("bad_address", true);
			return;
		}
		Connection c = new Connection(target, mc.getUser(), mc.player.getUUID());
		conn = c;
		status = Status.CONNECTING;
		sentPose = false;
		lastWatch = null;
		PoseCraft.LOGGER.info("Connecting to pose relay {}", target);
		Thread thread = new Thread(c::run, "PoseCraft-Relay");
		thread.setDaemon(true);
		thread.start();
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
				chat(Component.translatable("posecraft.relay.offline.custom", String.valueOf(c.target)).withStyle(ChatFormatting.YELLOW));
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

	/**
	 * One connection attempt and its session: plain TCP that opens like a Minecraft client joining a
	 * server, then frames (see {@link RelayWire}). Its own thread reads; sends go out on a writer thread.
	 */
	private static final class Connection {
		private static final byte[] CLOSE = new byte[0];

		final ServerAddress target;
		private final User user;
		/** Our UUID in this world. Same as the account's on normal servers; differs on offline-mode ones. */
		private final UUID worldId;
		final Queue<Runnable> events = new ConcurrentLinkedQueue<>();
		/** Logged in and welcomed (render thread). */
		boolean ready;
		private volatile Socket socket;
		private volatile boolean closed;
		private final BlockingQueue<byte[]> outbox = new ArrayBlockingQueue<>(64);

		Connection(ServerAddress target, User user, UUID worldId) {
			this.target = target;
			this.user = user;
			this.worldId = worldId;
		}

		void close() {
			closed = true;
			outbox.offer(CLOSE);
			Socket s = socket;
			if (s != null) {
				try {
					s.close();
				} catch (IOException ignored) {
				}
			}
		}

		void sendText(String json) {
			queue(RelayWire.frame(RelayWire.TEXT, json.getBytes(StandardCharsets.UTF_8)), true);
		}

		void sendBinary(byte[] data) {
			queue(RelayWire.frame(RelayWire.BINARY, data), true);
		}

		/** Sends a pose only if the link is keeping up; a slow link drops poses rather than queueing them. */
		boolean trySendBinary(byte[] data) {
			if (outbox.size() > 4) return false;
			return queue(RelayWire.frame(RelayWire.BINARY, data), false);
		}

		private boolean queue(byte[] frame, boolean important) {
			if (closed) return false;
			if (outbox.offer(frame)) return true;
			if (important) events.add(() -> lost(this, new IOException("relay link too slow")));
			return false;
		}

		/** Connection thread: connect, then read until the connection ends. */
		void run() {
			try {
				// Resolve like a Minecraft server address (including the DNS record playit.gg uses for its port).
				InetSocketAddress address = ServerNameResolver.DEFAULT.resolveAddress(target)
						.orElseThrow(() -> new IOException("unknown host " + target.getHost()))
						.asInetSocketAddress();
				Socket s = new Socket();
				socket = s;
				if (closed) return;
				s.connect(address, 5000);
				s.setTcpNoDelay(true);
				s.setSoTimeout(60_000); // the relay sends a keepalive every 15 s
				OutputStream out = new BufferedOutputStream(s.getOutputStream());
				out.write(RelayWire.handshake(target.getHost(), address.getPort()));
				out.flush();
				Thread writer = new Thread(() -> writeLoop(out), "PoseCraft-RelayWriter");
				writer.setDaemon(true);
				writer.start();

				InputStream in = new BufferedInputStream(s.getInputStream());
				while (!closed) {
					RelayWire.Frame frame = RelayWire.readFrame(in);
					switch (frame.kind()) {
						case RelayWire.TEXT -> handle(JsonParser.parseString(new String(frame.payload(), StandardCharsets.UTF_8)).getAsJsonObject());
						case RelayWire.BINARY -> receive(ByteBuffer.wrap(frame.payload()));
						default -> { } // keepalive
					}
				}
			} catch (Exception e) {
				if (!closed) events.add(() -> lost(this, e));
			} finally {
				close();
			}
		}

		private void writeLoop(OutputStream out) {
			long lastSend = System.nanoTime();
			try {
				while (!closed) {
					byte[] frame = outbox.poll(5, TimeUnit.SECONDS);
					if (frame == CLOSE) break;
					if (frame == null) {
						// Keep tunnels from timing out an idle connection.
						if (System.nanoTime() - lastSend < 15_000_000_000L) continue;
						frame = RelayWire.frame(RelayWire.KEEPALIVE, new byte[0]);
					}
					out.write(frame);
					if (outbox.isEmpty()) out.flush();
					lastSend = System.nanoTime();
				}
			} catch (IOException | InterruptedException e) {
				if (!closed) events.add(() -> lost(this, e));
			}
		}

		private void handle(JsonObject json) {
			switch (json.get("t").getAsString()) {
				case "hello" -> {
					String challenge = json.get("challenge").getAsString();
					boolean auth = json.get("auth").getAsBoolean();
					// Logging in with Mojang is a blocking web request: keep it off the reading thread.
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
	}
}
