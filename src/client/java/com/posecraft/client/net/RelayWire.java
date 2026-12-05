package com.posecraft.client.net;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import net.minecraft.SharedConstants;

/**
 * The relay's byte format. A connection opens like a Minecraft client joining a server (a
 * handshake packet, then a "login start" packet), so it passes through tunnels made for Minecraft,
 * such as playit.gg's free "Minecraft Java" tunnels, which wait for both before connecting through.
 * After that both sides exchange frames:
 * {@code [VarInt length][kind][payload]}.
 *
 * <p>The relay has its own copy of this format (com.posecraft.relay.Wire); keep them in step.
 */
final class RelayWire {
	static final byte TEXT = 0, BINARY = 1, KEEPALIVE = 2;
	static final int MAX_FRAME = 16 * 1024;
	/** Handshake "next state": login, as a joining client would send. */
	private static final int NEXT_STATE_LOGIN = 2;

	private RelayWire() {}

	record Frame(byte kind, byte[] payload) {}

	/** The opening Minecraft packets (handshake and login start), with their length prefixes. */
	static byte[] handshake(String host, int port) {
		ByteArrayOutputStream packet = new ByteArrayOutputStream();
		packet.write(0); // packet id: handshake
		writeVarInt(packet, SharedConstants.getProtocolVersion());
		byte[] hostBytes = host.getBytes(StandardCharsets.UTF_8);
		writeVarInt(packet, hostBytes.length);
		packet.writeBytes(hostBytes);
		packet.write((port >> 8) & 0xFF);
		packet.write(port & 0xFF);
		writeVarInt(packet, NEXT_STATE_LOGIN);
		// Login start: a placeholder name and an empty UUID. The real login happens over the relay
		// protocol; this only satisfies the tunnel.
		ByteArrayOutputStream login = new ByteArrayOutputStream();
		login.write(0); // packet id: login start
		byte[] name = "PoseCraft".getBytes(StandardCharsets.UTF_8);
		writeVarInt(login, name.length);
		login.writeBytes(name);
		login.writeBytes(new byte[16]);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		writeVarInt(out, packet.size());
		out.writeBytes(packet.toByteArray());
		writeVarInt(out, login.size());
		out.writeBytes(login.toByteArray());
		return out.toByteArray();
	}

	static byte[] frame(byte kind, byte[] payload) {
		ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + 4);
		writeVarInt(out, payload.length + 1);
		out.write(kind);
		out.writeBytes(payload);
		return out.toByteArray();
	}

	static Frame readFrame(InputStream in) throws IOException {
		int length = readVarInt(in);
		if (length < 1 || length > MAX_FRAME) throw new IOException("bad frame length " + length);
		byte[] data = in.readNBytes(length);
		if (data.length < length) throw new EOFException();
		return new Frame(data[0], Arrays.copyOfRange(data, 1, data.length));
	}

	private static int readVarInt(InputStream in) throws IOException {
		int value = 0;
		for (int shift = 0; shift < 35; shift += 7) {
			int b = in.read();
			if (b < 0) throw new EOFException();
			value |= (b & 0x7F) << shift;
			if ((b & 0x80) == 0) return value;
		}
		throw new IOException("VarInt too long");
	}

	private static void writeVarInt(ByteArrayOutputStream out, int value) {
		while ((value & ~0x7F) != 0) {
			out.write((value & 0x7F) | 0x80);
			value >>>= 7;
		}
		out.write(value);
	}
}
