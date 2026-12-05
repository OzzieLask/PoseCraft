package com.posecraft.relay;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * The relay's byte format. A connection opens like a Minecraft client joining a server (a standard
 * handshake packet, then a "login start" packet), so it passes through tunnels and proxies made
 * for Minecraft, such as playit.gg's free "Minecraft Java" tunnels, which wait for both before
 * connecting through. After that both sides exchange frames:
 * {@code [VarInt length][kind][payload]}, where kind is {@link #TEXT} (UTF-8 JSON),
 * {@link #BINARY} (poses) or {@link #KEEPALIVE}.
 *
 * <p>The mod has its own copy of this format (com.posecraft.client.net.RelayWire); keep them in step.
 */
final class Wire {
	static final byte TEXT = 0, BINARY = 1, KEEPALIVE = 2;
	static final int MAX_FRAME = 16 * 1024;
	private static final int MAX_HANDSHAKE = 1024;
	private static final byte[] PROXY_V2 = {13, 10, 13, 10, 0, 13, 10, 81, 85, 73, 84, 10};

	private Wire() {}

	/** One received frame. */
	record Frame(byte kind, byte[] payload) {}

	/**
	 * Skips a PROXY protocol header (v1 or v2) if the tunnel adds one, so it works whether or not
	 * "Proxy Protocol" is switched on for the tunnel. {@code in} must support mark/reset.
	 */
	static void skipProxyHeader(InputStream in) throws IOException {
		in.mark(16);
		byte[] start = in.readNBytes(12);
		if (Arrays.equals(start, PROXY_V2)) {
			in.readNBytes(2); // version/command, family
			int length = (in.read() << 8) | in.read();
			if (length < 0 || length > 512) throw new IOException("bad PROXY v2 header");
			skip(in, length);
			return;
		}
		if (start.length >= 6 && new String(start, 0, 6, java.nio.charset.StandardCharsets.US_ASCII).equals("PROXY ")) {
			in.reset();
			for (int i = 0; i < 108; i++) {
				int b = in.read();
				if (b < 0) throw new EOFException();
				if (b == '\n') return;
			}
			throw new IOException("bad PROXY v1 header");
		}
		in.reset();
	}

	/**
	 * Reads (and ignores) the Minecraft packets a connection starts with: the handshake and, when it
	 * asks for the login state, the "login start" packet after it.
	 */
	static void readHandshake(InputStream in) throws IOException {
		byte[] handshake = readPacket(in);
		java.io.ByteArrayInputStream h = new java.io.ByteArrayInputStream(handshake, 1, handshake.length - 1);
		readVarInt(h); // protocol version
		int hostLength = readVarInt(h);
		if (hostLength < 0 || h.skip(hostLength + 2L) < hostLength + 2L) throw new IOException("not a PoseCraft connection");
		int nextState = readVarInt(h);
		if (nextState == 2) readPacket(in); // login start
	}

	private static byte[] readPacket(InputStream in) throws IOException {
		int length = readVarInt(in);
		if (length < 1 || length > MAX_HANDSHAKE) throw new IOException("not a PoseCraft connection");
		byte[] packet = in.readNBytes(length);
		if (packet.length < length || packet[0] != 0) throw new IOException("not a PoseCraft connection");
		return packet;
	}

	static Frame readFrame(InputStream in) throws IOException {
		int length = readVarInt(in);
		if (length < 1 || length > MAX_FRAME) throw new IOException("bad frame length " + length);
		byte[] data = in.readNBytes(length);
		if (data.length < length) throw new EOFException();
		return new Frame(data[0], Arrays.copyOfRange(data, 1, data.length));
	}

	/** A whole frame, ready to write. */
	static byte[] frame(byte kind, byte[] payload) {
		int length = payload.length + 1;
		byte[] out = new byte[varIntSize(length) + length];
		int i = writeVarInt(out, 0, length);
		out[i++] = kind;
		System.arraycopy(payload, 0, out, i, payload.length);
		return out;
	}

	static void write(OutputStream out, byte[] frame) throws IOException {
		out.write(frame);
	}

	static int readVarInt(InputStream in) throws IOException {
		int value = 0;
		for (int shift = 0; shift < 35; shift += 7) {
			int b = in.read();
			if (b < 0) throw new EOFException();
			value |= (b & 0x7F) << shift;
			if ((b & 0x80) == 0) return value;
		}
		throw new IOException("VarInt too long");
	}

	private static int varIntSize(int value) {
		int size = 1;
		while ((value & ~0x7F) != 0) {
			value >>>= 7;
			size++;
		}
		return size;
	}

	private static int writeVarInt(byte[] out, int i, int value) {
		while ((value & ~0x7F) != 0) {
			out[i++] = (byte) ((value & 0x7F) | 0x80);
			value >>>= 7;
		}
		out[i++] = (byte) value;
		return i;
	}

	private static void skip(InputStream in, int n) throws IOException {
		if (in.readNBytes(n).length < n) throw new EOFException();
	}
}
