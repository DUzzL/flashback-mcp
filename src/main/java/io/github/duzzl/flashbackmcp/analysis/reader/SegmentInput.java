package io.github.duzzl.flashbackmcp.analysis.reader;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.zip.CRC32;

/**
 * The inflated bytes of one segment file, read front to back. Every byte read (or skipped) is counted against the
 * reader's total limit and goes into the segment's CRC-32 and SHA-256, so the hash covers exactly what Flashback plays.
 */
final class SegmentInput {
	/** Thrown when the file ends inside a structure (a record header or payload). */
	static final class Truncated extends EOFException {
		Truncated() {
			super("The segment ends inside a record");
		}
	}

	/** Shared limit for the inflated bytes of all segments together. */
	interface Budget {
		void consume(long bytes) throws IOException;
	}

	private final InputStream in;
	private final Budget budget;
	private final CRC32 crc = new CRC32();
	private final MessageDigest sha = FlashbackReader.sha256();
	private final byte[] scratch = new byte[1 << 16];
	private long position;

	SegmentInput(InputStream raw, Budget budget) {
		this.in = new BufferedInputStream(raw, 1 << 16);
		this.budget = budget;
	}

	long position() {
		return position;
	}

	/** One byte, or -1 at the end of the file. */
	int read() throws IOException {
		int b = in.read();
		if (b >= 0) {
			account(1);
			crc.update(b);
			sha.update((byte) b);
		}
		return b;
	}

	private int readByte() throws IOException {
		int b = read();
		if (b < 0) {
			throw new Truncated();
		}
		return b;
	}

	int readInt() throws IOException {
		return readByte() << 24 | readByte() << 16 | readByte() << 8 | readByte();
	}

	/** A Minecraft VarInt whose first byte was already read. At most 5 bytes. */
	int readVarInt(int first) throws IOException {
		int value = first & 0x7F;
		int b = first;
		int shift = 7;
		while ((b & 0x80) != 0) {
			if (shift >= 35) {
				throw new IOException("VarInt too long");
			}
			b = readByte();
			value |= (b & 0x7F) << shift;
			shift += 7;
		}
		return value;
	}

	int readVarInt() throws IOException {
		return readVarInt(readByte());
	}

	/** Exactly {@code length} bytes; the caller bounds the length. */
	byte[] readBytes(int length) throws IOException {
		byte[] data = in.readNBytes(length);
		account(data.length);
		crc.update(data, 0, data.length);
		sha.update(data, 0, data.length);
		if (data.length != length) {
			throw new Truncated();
		}
		return data;
	}

	/** Skips {@code length} bytes; they are still counted and hashed. */
	void skip(long length) throws IOException {
		long left = length;
		while (left > 0) {
			int read = in.read(scratch, 0, (int) Math.min(scratch.length, left));
			if (read < 0) {
				throw new Truncated();
			}
			account(read);
			crc.update(scratch, 0, read);
			sha.update(scratch, 0, read);
			left -= read;
		}
	}

	/** Reads up to one scratch buffer (64 KiB); returns the number of bytes, or -1 at the end of the file. */
	int drainSome() throws IOException {
		int read = in.read(scratch);
		if (read > 0) {
			account(read);
			crc.update(scratch, 0, read);
			sha.update(scratch, 0, read);
		}
		return read;
	}

	long crc32() {
		return crc.getValue();
	}

	byte[] sha256() {
		return sha.digest();
	}

	private void account(int bytes) throws IOException {
		position += bytes;
		budget.consume(bytes);
	}
}
