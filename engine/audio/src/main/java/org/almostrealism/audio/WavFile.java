/*
 * Inspired by the work of A.Greensted (http://www.labbookpages.co.uk)
 *
 * File format is based on the information from
 * http://www.sonicspot.com/guide/wavefiles.html
 * http://www.blitter.com/~russtopia/MIDI/~jglatt/tech/wave.htm
 */

package org.almostrealism.audio;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;

import java.util.stream.IntStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.io.OutputStream;
import java.io.PrintStream;

/**
 * Low-level WAV audio file reader and writer.
 *
 * <p>WavFile provides direct access to read and write uncompressed PCM WAV files,
 * supporting multiple bit depths (2-64 bits), sample rates, and channel counts.
 * It handles the RIFF/WAVE file format including header parsing, data chunk
 * management, and proper byte alignment.</p>
 *
 * <p>Reading also accepts IEEE-float samples (format code 3, 32 or 64 bits) and
 * {@code WAVE_FORMAT_EXTENSIBLE} headers whose sub-format is integer PCM or IEEE
 * float; float samples are read through the normalised {@code readFrames}
 * overloads only. Writing always produces integer PCM.</p>
 *
 * <h2>Reading WAV Files</h2>
 * <pre>{@code
 * try (WavFile wav = WavFile.openWavFile(new File("input.wav"))) {
 *     int channels = wav.getNumChannels();
 *     long frames = wav.getNumFrames();
 *     long sampleRate = wav.getSampleRate();
 *
 *     double[][] buffer = new double[channels][(int) frames];
 *     wav.readFrames(buffer, (int) frames);
 * }
 * }</pre>
 *
 * <h2>Writing WAV Files</h2>
 * <pre>{@code
 * try (WavFile wav = WavFile.newWavFile(new File("output.wav"),
 *         2, 44100, 24, 44100L)) {
 *     double[][] buffer = new double[2][44100];
 *     wav.writeFrames(buffer, 44100);
 * }
 * }</pre>
 *
 * @see WaveData
 * @see WaveOutput
 */
public class WavFile implements AutoCloseable {

	/**
	 * The IO state of a WavFile instance, used for sanity checking operations.
	 */
	private enum ReaderState {
		/** The file is open for reading. */
		READING,
		/** The file is open for writing. */
		WRITING,
		/** The file has been closed. */
		CLOSED
	}

	/** Size of the internal IO buffer in bytes. */
	private final static int BUFFER_SIZE = 4096;

	/** Chunk ID for the format chunk in a WAV file. */
	private final static int FMT_CHUNK_ID = 0x20746D66;
	/** Chunk ID for the data chunk in a WAV file. */
	private final static int DATA_CHUNK_ID = 0x61746164;
	/** Chunk ID for the RIFF container chunk. */
	private final static int RIFF_CHUNK_ID = 0x46464952;
	/** Type ID identifying the WAVE format within the RIFF container. */
	private final static int RIFF_TYPE_ID = 0x45564157;
	/** Chunk ID for the sampler ({@code smpl}) chunk. */
	private final static int SMPL_CHUNK_ID = 0x6C706D73;

	/** Size in bytes of the fixed fields of a {@code smpl} chunk's data, before any sample loops. */
	private final static int SMPL_CHUNK_BASE_SIZE = 36;
	/** Size in bytes of a single sample loop record within a {@code smpl} chunk. */
	private final static int SMPL_LOOP_SIZE = 24;

	/** The file that will be read from or written to. */
	private File file;
	/** The current IO state of the WAV file, used for sanity checking. */
	private ReaderState readerState;
	/** The number of bytes required to store a single sample. */
	private int bytesPerSample;
	/** The number of frames within the data section. */
	private long numFrames;
	/** The output stream used for writing data. */
	private OutputStream oStream;
	/** The input stream used for reading data. */
	private FileInputStream iStream;
	/** Scaling factor used for int-to-float conversion. */
	private double floatScale;
	/** Offset factor used for int-to-float conversion. */
	private double floatOffset;
	/** Whether an extra byte at the end of the data chunk is required for word alignment. */
	private boolean wordAlignAdjust;

	/** Number of audio channels (2 bytes unsigned, 1 to 65535). */
	private int numChannels;
	/** Sample rate in Hz (4 bytes unsigned, stored as long to handle unsigned values). */
	private long sampleRate;
	/** Block alignment in bytes (2 bytes unsigned). */
	private int blockAlign;
	/** Number of valid bits per sample (2 bytes unsigned). */
	private int validBits;
	/** Whether the samples are IEEE floating point rather than integers. */
	private boolean floatingPoint;
	/** Speaker positions of the channels, from a {@code WAVE_FORMAT_EXTENSIBLE} header, or 0. */
	private long channelMask;

	/** MIDI unity (root) note read from a {@code smpl} chunk, or -1 if none was present. */
	private int unityNote = -1;
	/** MIDI pitch fraction read from a {@code smpl} chunk; meaningful only when {@link #unityNote} is set. */
	private int pitchFraction;

	/** Local buffer used for IO operations. */
	private final byte[] buffer;
	/** Points to the current position in the local buffer. */
	private int bufferPointer;
	/** Number of bytes read after the last read into the local buffer. */
	private int bytesRead;
	/** Current number of frames read or written. */
	private long frameCounter;

	/**
	 * Sampler metadata written as a standard RIFF {@code smpl} chunk, so that a sampler loading the
	 * file knows which note the recording represents rather than assuming its own default. It carries
	 * the MIDI unity (root) note and pitch fraction, and optionally a single sample loop.
	 *
	 * <p>The remaining {@code smpl} fields a sampler expects — manufacturer, product, SMPTE format and
	 * offset, and sampler-specific data — are written as zero, and the sample period is derived from
	 * the file's sample rate; none of those need to be supplied here.</p>
	 */
	public static class SamplerInfo {
		/** The MIDI unity (root) note the recording represents, 0 to 127. */
		private final int unityNote;
		/** The MIDI pitch fraction, a fraction of a semitone above {@link #unityNote} (0 for none). */
		private final int pitchFraction;
		/** Whether a single sample loop is written. */
		private final boolean looping;
		/** The first frame of the loop, when {@link #looping}. */
		private final int loopStart;
		/** The last frame of the loop, when {@link #looping}. */
		private final int loopEnd;

		/**
		 * Creates sampler metadata for a recording of the given root note, with no pitch fraction
		 * and no loop.
		 *
		 * @param unityNote the MIDI unity (root) note, 0 to 127
		 */
		public SamplerInfo(int unityNote) {
			this(unityNote, 0);
		}

		/**
		 * Creates sampler metadata for a recording of the given root note and pitch fraction, with
		 * no loop.
		 *
		 * @param unityNote     the MIDI unity (root) note, 0 to 127
		 * @param pitchFraction the MIDI pitch fraction above the unity note, or 0 for none
		 */
		public SamplerInfo(int unityNote, int pitchFraction) {
			this(unityNote, pitchFraction, false, 0, 0);
		}

		/**
		 * Creates sampler metadata for a recording of the given root note and pitch fraction with a
		 * single sample loop.
		 *
		 * @param unityNote     the MIDI unity (root) note, 0 to 127
		 * @param pitchFraction the MIDI pitch fraction above the unity note, or 0 for none
		 * @param loopStart     the first frame of the loop
		 * @param loopEnd       the last frame of the loop
		 * @return the sampler metadata
		 */
		public static SamplerInfo looping(int unityNote, int pitchFraction, int loopStart, int loopEnd) {
			return new SamplerInfo(unityNote, pitchFraction, true, loopStart, loopEnd);
		}

		/**
		 * Creates sampler metadata with all fields given explicitly.
		 *
		 * @param unityNote     the MIDI unity (root) note, 0 to 127
		 * @param pitchFraction the MIDI pitch fraction above the unity note, or 0 for none
		 * @param looping       whether a single sample loop is written
		 * @param loopStart     the first frame of the loop, when {@code looping}
		 * @param loopEnd       the last frame of the loop, when {@code looping}
		 */
		private SamplerInfo(int unityNote, int pitchFraction, boolean looping, int loopStart, int loopEnd) {
			this.unityNote = unityNote;
			this.pitchFraction = pitchFraction;
			this.looping = looping;
			this.loopStart = loopStart;
			this.loopEnd = loopEnd;
		}

		/**
		 * Returns the MIDI unity (root) note.
		 *
		 * @return the unity note
		 */
		public int getUnityNote() { return unityNote; }

		/**
		 * Returns the MIDI pitch fraction above the unity note.
		 *
		 * @return the pitch fraction
		 */
		public int getPitchFraction() { return pitchFraction; }

		/**
		 * Returns the number of sample loops this metadata writes, which is zero or one.
		 *
		 * @return the loop count
		 */
		public int getLoopCount() { return looping ? 1 : 0; }
	}

	/**
	 * Private constructor. Use {@link #newWavFile} or {@link #openWavFile} to create instances.
	 */
	private WavFile() {
		buffer = new byte[BUFFER_SIZE];
	}

	/**
	 * Returns the number of audio channels in this WAV file.
	 *
	 * @return the number of channels
	 */
	public int getNumChannels() {
		return numChannels;
	}

	/**
	 * Returns the total number of frames in this WAV file.
	 *
	 * @return the number of frames
	 */
	public long getNumFrames() {
		return numFrames;
	}

	/**
	 * Returns the duration of this WAV file in seconds.
	 *
	 * @return the duration in seconds
	 */
	public double getDuration() { return ((double) numFrames) / getSampleRate(); }

	/**
	 * Returns the number of frames remaining to be read.
	 *
	 * @return the number of unread frames
	 */
	public long getFramesRemaining() { return numFrames - frameCounter; }

	/**
	 * Returns the sample rate of this WAV file in Hz.
	 *
	 * @return the sample rate in Hz
	 */
	public long getSampleRate() { return sampleRate; }

	/**
	 * Returns the number of valid bits per sample.
	 *
	 * @return the valid bit depth
	 */
	public int getValidBits() { return validBits; }

	/**
	 * Returns whether the samples are IEEE floating point (format code 3, or an
	 * extensible header with the IEEE-float sub-format) rather than integers.
	 * Floating-point samples can only be read through the normalised
	 * {@code readFrames} overloads.
	 *
	 * @return true for floating-point samples
	 */
	public boolean isFloatingPoint() { return floatingPoint; }

	/**
	 * Returns the speaker positions of the channels declared by a
	 * {@code WAVE_FORMAT_EXTENSIBLE} header, or 0 when the header declares none.
	 *
	 * @return the channel mask
	 */
	public long getChannelMask() { return channelMask; }

	/**
	 * Returns the MIDI unity (root) note read from a {@code smpl} chunk, or -1 if the file had no
	 * {@code smpl} chunk ahead of its data. The note is available only after {@link #openWavFile}.
	 *
	 * @return the MIDI unity note, or -1 if none was present
	 */
	public int getUnityNote() { return unityNote; }

	/**
	 * Returns the MIDI pitch fraction read from a {@code smpl} chunk; meaningful only when
	 * {@link #getUnityNote()} returned a value other than -1.
	 *
	 * @return the MIDI pitch fraction
	 */
	public int getPitchFraction() { return pitchFraction; }

	/**
	 * Creates a new WavFile for writing to the specified file.
	 *
	 * @param file        the output file
	 * @param numChannels the number of audio channels
	 * @param numFrames   the total number of frames to write
	 * @param validBits   the bit depth
	 * @param sampleRate  the sample rate in Hz
	 * @return a new WavFile ready for writing
	 * @throws IOException if the file cannot be opened or the parameters are invalid
	 */
	public static WavFile newWavFile(File file, int numChannels, long numFrames, int validBits, long sampleRate) throws IOException {
		return newWavFile(file, new FileOutputStream(file), numChannels, numFrames, validBits, sampleRate, null);
	}

	/**
	 * Creates a new WavFile for writing to the specified file, with sampler metadata recorded as a
	 * {@code smpl} chunk.
	 *
	 * @param file         the output file
	 * @param numChannels  the number of audio channels
	 * @param numFrames    the total number of frames to write
	 * @param validBits    the bit depth
	 * @param sampleRate   the sample rate in Hz
	 * @param samplerInfo  the sampler metadata to record, or null to write no {@code smpl} chunk
	 * @return a new WavFile ready for writing
	 * @throws IOException if the file cannot be opened or the parameters are invalid
	 */
	public static WavFile newWavFile(File file, int numChannels, long numFrames, int validBits, long sampleRate,
									 SamplerInfo samplerInfo) throws IOException {
		return newWavFile(file, new FileOutputStream(file), numChannels, numFrames, validBits, sampleRate, samplerInfo);
	}

	/**
	 * Creates a new WavFile for writing to the specified output stream.
	 *
	 * @param stream      the output stream to write to
	 * @param numChannels the number of audio channels
	 * @param numFrames   the total number of frames to write
	 * @param validBits   the bit depth
	 * @param sampleRate  the sample rate in Hz
	 * @return a new WavFile ready for writing
	 * @throws IOException if the parameters are invalid
	 */
	public static WavFile newWavFile(OutputStream stream, int numChannels, long numFrames, int validBits, long sampleRate) throws IOException {
		return newWavFile(null, stream, numChannels, numFrames, validBits, sampleRate, null);
	}

	/**
	 * Creates a new WavFile for writing to a file and/or stream without a {@code smpl} chunk.
	 *
	 * @param file        the output file, or null if writing to stream only
	 * @param stream      the output stream to write to
	 * @param numChannels the number of audio channels
	 * @param numFrames   the total number of frames to write
	 * @param validBits   the bit depth
	 * @param sampleRate  the sample rate in Hz
	 * @return a new WavFile ready for writing
	 * @throws IOException if the parameters are invalid
	 */
	protected static WavFile newWavFile(File file, OutputStream stream, int numChannels, long numFrames, int validBits, long sampleRate) throws IOException {
		return newWavFile(file, stream, numChannels, numFrames, validBits, sampleRate, null);
	}

	/**
	 * Creates a new WavFile for writing to a file and/or stream.
	 *
	 * @param file        the output file, or null if writing to stream only
	 * @param stream      the output stream to write to
	 * @param numChannels the number of audio channels
	 * @param numFrames   the total number of frames to write
	 * @param validBits   the bit depth
	 * @param sampleRate  the sample rate in Hz
	 * @param samplerInfo the sampler metadata to record as a {@code smpl} chunk, or null for none
	 * @return a new WavFile ready for writing
	 * @throws IOException if the parameters are invalid
	 */
	protected static WavFile newWavFile(File file, OutputStream stream, int numChannels, long numFrames, int validBits, long sampleRate, SamplerInfo samplerInfo) throws IOException {
		WavFile wavFile = new WavFile();
		wavFile.file = file;
		wavFile.numChannels = numChannels;
		wavFile.numFrames = numFrames;
		wavFile.sampleRate = sampleRate;
		wavFile.bytesPerSample = (validBits + 7) / 8;
		wavFile.blockAlign = wavFile.bytesPerSample * numChannels;
		wavFile.validBits = validBits;

		// Sanity check arguments
		if (numChannels < 1 || numChannels > 65535)
			throw new IOException("Illegal number of channels, valid range 1 to 65536");
		if (numFrames < 0) throw new IOException("Number of frames must be positive");
		if (validBits < 2 || validBits > 65535)
			throw new IOException("Illegal number of valid bits, valid range 2 to 65536");
		if (sampleRate < 0) throw new IOException("Sample rate must be positive");

		// Output stream for writing data
		wavFile.oStream = stream;

		// Calculate the chunk sizes
		long dataChunkSize = wavFile.blockAlign * numFrames;
		long smplChunkSize = samplerInfo == null ? 0 :
				8 + SMPL_CHUNK_BASE_SIZE + (long) samplerInfo.getLoopCount() * SMPL_LOOP_SIZE;
		long mainChunkSize = 4 +    // Riff Type
				8 +    // Format ID and size
				16 +   // Format data
				smplChunkSize +    // Sampler chunk (ID, size and data), when present
				8 +    // Data ID and size
				dataChunkSize;

		// Chunks must be word aligned, so if odd number of audio data bytes
		// adjust the main chunk size
		if (dataChunkSize % 2 == 1) {
			mainChunkSize += 1;
			wavFile.wordAlignAdjust = true;
		} else {
			wavFile.wordAlignAdjust = false;
		}

		// Set the main chunk size
		putLE(RIFF_CHUNK_ID, wavFile.buffer, 0, 4);
		putLE(mainChunkSize, wavFile.buffer, 4, 4);
		putLE(RIFF_TYPE_ID, wavFile.buffer, 8, 4);

		// Write out the header
		wavFile.oStream.write(wavFile.buffer, 0, 12);

		// Put format data in buffer
		long averageBytesPerSecond = sampleRate * wavFile.blockAlign;

		putLE(FMT_CHUNK_ID, wavFile.buffer, 0, 4);        // Chunk ID
		putLE(16, wavFile.buffer, 4, 4);        // Chunk Data Size
		putLE(1, wavFile.buffer, 8, 2);        // Compression Code (Uncompressed)
		putLE(numChannels, wavFile.buffer, 10, 2);        // Number of channels
		putLE(sampleRate, wavFile.buffer, 12, 4);        // Sample Rate
		putLE(averageBytesPerSecond, wavFile.buffer, 16, 4);        // Average Bytes Per Second
		putLE(wavFile.blockAlign, wavFile.buffer, 20, 2);        // Block Align
		putLE(validBits, wavFile.buffer, 22, 2);        // Valid Bits

		// Write Format Chunk
		wavFile.oStream.write(wavFile.buffer, 0, 24);

		// Write the sampler chunk, before the data chunk, when sampler metadata was supplied
		if (samplerInfo != null) wavFile.writeSamplerChunk(samplerInfo);

		// Start Data Chunk
		putLE(DATA_CHUNK_ID, wavFile.buffer, 0, 4);        // Chunk ID
		putLE(dataChunkSize, wavFile.buffer, 4, 4);        // Chunk Data Size

		// Write Format Chunk
		wavFile.oStream.write(wavFile.buffer, 0, 8);

		// Calculate the scaling factor for converting to a normalised double
		if (wavFile.validBits > 8) {
			// If more than 8 validBits, data is signed
			// Conversion required multiplying by magnitude of max positive value
			wavFile.floatOffset = 0;
			wavFile.floatScale = Long.MAX_VALUE >> (64 - wavFile.validBits);
		} else {
			// Else if 8 or less validBits, data is unsigned
			// Conversion required dividing by max positive value
			wavFile.floatOffset = 1;
			wavFile.floatScale = 0.5 * ((1 << wavFile.validBits) - 1);
		}

		// Finally, set the IO State
		wavFile.bufferPointer = 0;
		wavFile.bytesRead = 0;
		wavFile.frameCounter = 0;
		wavFile.readerState = ReaderState.WRITING;

		return wavFile;
	}

	/**
	 * Writes a standard RIFF {@code smpl} chunk carrying the given sampler metadata to the output
	 * stream. The fixed fields other than the unity note, pitch fraction and sample period are
	 * written as zero; the sample period is {@code 1e9 / sampleRate} nanoseconds.
	 *
	 * @param info the sampler metadata to write
	 * @throws IOException if the output stream encounters an error
	 */
	private void writeSamplerChunk(SamplerInfo info) throws IOException {
		int loops = info.getLoopCount();
		long samplePeriod = sampleRate == 0 ? 0 : (long) (1_000_000_000.0 / sampleRate);

		putLE(SMPL_CHUNK_ID, buffer, 0, 4);                              // Chunk ID
		putLE(SMPL_CHUNK_BASE_SIZE + (long) loops * SMPL_LOOP_SIZE, buffer, 4, 4); // Chunk Data Size
		putLE(0, buffer, 8, 4);                                         // Manufacturer
		putLE(0, buffer, 12, 4);                                        // Product
		putLE(samplePeriod, buffer, 16, 4);                             // Sample Period (ns)
		putLE(info.getUnityNote(), buffer, 20, 4);                      // MIDI Unity Note
		putLE(info.getPitchFraction(), buffer, 24, 4);                  // MIDI Pitch Fraction
		putLE(0, buffer, 28, 4);                                        // SMPTE Format
		putLE(0, buffer, 32, 4);                                        // SMPTE Offset
		putLE(loops, buffer, 36, 4);                                    // Number of Sample Loops
		putLE(0, buffer, 40, 4);                                        // Sampler Data

		if (loops > 0) {
			putLE(0, buffer, 44, 4);                                    // Cue Point ID
			putLE(0, buffer, 48, 4);                                    // Loop Type (forward)
			putLE(info.loopStart, buffer, 52, 4);                       // Loop Start
			putLE(info.loopEnd, buffer, 56, 4);                         // Loop End
			putLE(0, buffer, 60, 4);                                    // Loop Fraction
			putLE(0, buffer, 64, 4);                                    // Play Count (infinite)
		}

		oStream.write(buffer, 0, 8 + SMPL_CHUNK_BASE_SIZE + loops * SMPL_LOOP_SIZE);
	}

	/** Opens and parses the header of the specified WAV file for reading. */
	public static WavFile openWavFile(File file) throws IOException {
		// Instantiate new Wavfile and store the file reference
		WavFile wavFile = new WavFile();
		wavFile.file = file;

		// Create a new file input stream for reading file data
		wavFile.iStream = new FileInputStream(file);

		try {
			readHeader(wavFile);
		} catch (IOException | RuntimeException e) {
			wavFile.iStream.close();
			throw e;
		}

		return wavFile;
	}

	/**
	 * Parses the RIFF header of a WAV file whose input stream is open, leaving the
	 * stream positioned at the start of the sample data and the reader ready to
	 * read frames. {@link #openWavFile(File)} closes the stream when this throws,
	 * so a malformed file does not leak an open file descriptor.
	 *
	 * <p>A PCM sample narrower than its byte container (12 bits in two bytes, 20 in
	 * three) is stored left-justified with zero low bits, so signed samples are
	 * normalised by the container's range {@code 2^(8 * bytesPerSample - 1)}, not by
	 * {@code 2^(validBits - 1)}; this is the scaling every other PCM reader in the
	 * library applies. The power of two is computed in floating point because an
	 * integer shift overflows at 32 and 64 bits and would sign-invert every sample.
	 * Unsigned samples of 8 bits or fewer are normalised about the midpoint of their
	 * valid-bit range, scaled up by the zero low bits left-justification leaves, so a
	 * 4-bit sample of 15 (stored as {@code 0xF0}) reads as full scale.</p>
	 *
	 * @param wavFile the file being opened, with its input stream set
	 * @throws IOException if the header is missing, malformed or unsupported
	 */
	private static void readHeader(WavFile wavFile) throws IOException {
		File file = wavFile.file;

		// Read the first 12 bytes of the file
		int bytesRead = wavFile.iStream.read(wavFile.buffer, 0, 12);
		if (bytesRead != 12) throw new IOException("Not enough wav file bytes for header");

		// Extract parts from the header
		long riffChunkID = getLE(wavFile.buffer, 0, 4);
		long chunkSize = getLE(wavFile.buffer, 4, 4);
		long riffTypeID = getLE(wavFile.buffer, 8, 4);

		// Check the header bytes contains the correct signature
		if (riffChunkID != RIFF_CHUNK_ID) throw new IOException("Invalid Wav Header data, incorrect riff chunk ID");
		if (riffTypeID != RIFF_TYPE_ID) throw new IOException("Invalid Wav Header data, incorrect riff type ID");

		// Check that the file size matches the number of bytes listed in header
		if (file.length() != chunkSize + 8) {
			throw new IOException("Header chunk size (" + chunkSize + ") does not match file size (" + file.length() + ")");
		}

		boolean foundFormat = false;
		boolean foundData = false;

		// Search for the Format and Data Chunks
		while (true) {
			// Read the first 8 bytes of the chunk (ID and chunk size)
			bytesRead = wavFile.iStream.read(wavFile.buffer, 0, 8);
			if (bytesRead == -1) throw new IOException("Reached end of file without finding format chunk");
			if (bytesRead != 8) throw new IOException("Could not read chunk header");

			// Extract the chunk ID and Size
			long chunkID = getLE(wavFile.buffer, 0, 4);
			chunkSize = getLE(wavFile.buffer, 4, 4);

			// Word align the chunk size
			// chunkSize specifies the number of bytes holding data. However,
			// the data should be word aligned (2 bytes) so we need to calculate
			// the actual number of bytes in the chunk
			long numChunkBytes = (chunkSize % 2 == 1) ? chunkSize + 1 : chunkSize;

			if (chunkID == FMT_CHUNK_ID) {
				foundFormat = true;
				WavFormat format = new WavFormat(wavFile.iStream, chunkSize);
				wavFile.setFormat(format);
				numChunkBytes -= format.getBytesRead();
				if (numChunkBytes > 0) skipFully(wavFile.iStream, numChunkBytes);
			} else if (chunkID == SMPL_CHUNK_ID && chunkSize >= SMPL_CHUNK_BASE_SIZE) {
				readFully(wavFile.iStream, wavFile.buffer, 0, SMPL_CHUNK_BASE_SIZE);

				wavFile.unityNote = (int) getLE(wavFile.buffer, 12, 4);
				wavFile.pitchFraction = (int) getLE(wavFile.buffer, 16, 4);

				numChunkBytes -= SMPL_CHUNK_BASE_SIZE;
				if (numChunkBytes > 0) skipFully(wavFile.iStream, numChunkBytes);
			} else if (chunkID == DATA_CHUNK_ID) {
				// Check if we've found the format chunk,
				// If not, throw an exception as we need the format information
				// before we can read the data chunk
				if (!foundFormat) throw new IOException("Data chunk found before Format chunk");

				// Check that the chunkSize (wav data length) is a multiple of the
				// block align (bytes per frame)
				if (chunkSize % wavFile.blockAlign != 0)
					throw new IOException("Data Chunk size is not multiple of Block Align");

				long remaining = file.length() - wavFile.iStream.getChannel().position();
				if (chunkSize > remaining) {
					throw new IOException("Data chunk size (" + chunkSize + ") exceeds the "
							+ remaining + " bytes left in the file");
				}

				// Calculate the number of frames
				wavFile.numFrames = chunkSize / wavFile.blockAlign;

				// Flag that we've found the wave data chunk
				foundData = true;

				break;
			} else {
				// If an unknown chunk ID is found, just skip over the chunk data
				wavFile.iStream.skip(numChunkBytes);
			}
		}

		// Throw an exception if no data chunk has been found
		if (!foundData) throw new IOException("Did not find a data chunk");

		// Calculate the scaling factor for converting to a normalised double
		int containerBits = 8 * wavFile.bytesPerSample;
		if (wavFile.floatingPoint) {
			// IEEE float samples are already normalised and are read without scaling
			wavFile.floatOffset = 0;
			wavFile.floatScale = 1;
		} else if (containerBits > 8) {
			// Signed samples, scaled by the container's range because a narrower sample is left-justified
			wavFile.floatOffset = 0;
			wavFile.floatScale = Math.scalb(1.0, containerBits - 1);
		} else {
			// Unsigned samples in a single byte, scaled by the valid-bit range shifted to its left-justified position
			wavFile.floatOffset = -1;
			wavFile.floatScale = Math.scalb(0.5 * ((1 << wavFile.validBits) - 1), containerBits - wavFile.validBits);
		}

		wavFile.bufferPointer = 0;
		wavFile.bytesRead = 0;
		wavFile.frameCounter = 0;
		wavFile.readerState = ReaderState.READING;
	}

	/**
	 * Records the sample layout a {@code fmt } chunk declares.
	 *
	 * @param format the parsed format chunk
	 */
	private void setFormat(WavFormat format) {
		numChannels = format.getChannels();
		sampleRate = format.getSampleRate();
		blockAlign = format.getBlockAlign();
		bytesPerSample = format.getBytesPerSample();
		validBits = format.getValidBits();
		floatingPoint = format.isFloatingPoint();
		channelMask = format.getChannelMask();
	}

	/**
	 * Reads a little-endian value from a byte buffer.
	 *
	 * @param buffer   the byte array to read from
	 * @param pos      the starting position in the buffer
	 * @param numBytes the number of bytes to read
	 * @return the value read as a long
	 */
	private static long getLE(byte[] buffer, int pos, int numBytes) {
		numBytes--;
		pos += numBytes;

		long val = buffer[pos] & 0xFF;
		for (int b = 0; b < numBytes; b++) val = (val << 8) + (buffer[--pos] & 0xFF);

		return val;
	}

	/**
	 * Reads exactly {@code length} bytes from the stream into the buffer, looping until they have
	 * all arrived, since {@link InputStream#read(byte[], int, int)} may return fewer bytes than
	 * requested even when the stream has not ended.
	 *
	 * @param stream the stream to read from
	 * @param buffer the buffer to read into
	 * @param offset the position in the buffer to read into
	 * @param length the number of bytes to read
	 * @throws IOException if the stream ends before {@code length} bytes are read, or on error
	 */
	private static void readFully(InputStream stream, byte[] buffer, int offset, int length) throws IOException {
		int total = 0;
		while (total < length) {
			int read = stream.read(buffer, offset + total, length - total);
			if (read < 0) throw new IOException("Reached end of file while reading " + length + " bytes");
			total += read;
		}
	}

	/**
	 * Skips exactly {@code count} bytes of the stream, looping until they are all consumed, since
	 * {@link InputStream#skip(long)} may skip fewer bytes than requested. When the stream ends
	 * before {@code count} bytes are skipped the skip stops, leaving the remaining bytes unskipped.
	 *
	 * @param stream the stream to skip
	 * @param count  the number of bytes to skip
	 * @throws IOException if the stream encounters an error
	 */
	private static void skipFully(InputStream stream, long count) throws IOException {
		long remaining = count;
		while (remaining > 0) {
			long skipped = stream.skip(remaining);
			if (skipped > 0) {
				remaining -= skipped;
			} else if (stream.read() < 0) {
				break;
			} else {
				remaining--;
			}
		}
	}

	/**
	 * Writes a little-endian value into a byte buffer.
	 *
	 * @param val      the value to write
	 * @param buffer   the byte array to write into
	 * @param pos      the starting position in the buffer
	 * @param numBytes the number of bytes to write
	 */
	private static void putLE(long val, byte[] buffer, int pos, int numBytes) {
		for (int b = 0; b < numBytes; b++) {
			buffer[pos] = (byte) (val & 0xFF);
			val >>= 8;
			pos++;
		}
	}

	/**
	 * Writes a single sample value into the output buffer, flushing when the buffer is full.
	 *
	 * @param val the sample value to write
	 * @throws IOException if the output stream encounters an error
	 */
	private void writeSample(long val) throws IOException {
		for (int b = 0; b < bytesPerSample; b++) {
			if (bufferPointer == BUFFER_SIZE) {
				oStream.write(buffer, 0, BUFFER_SIZE);
				bufferPointer = 0;
			}

			buffer[bufferPointer] = (byte) (val & 0xFF);
			val >>= 8;
			bufferPointer++;
		}
	}

	/**
	 * Converts a normalized sample to its integer PCM value, saturating values
	 * outside {@code [-1.0, 1.0]} at full scale. Without the clamp, an
	 * out-of-range value exceeds the sample's byte width and {@link #writeSample}
	 * keeps only its low bytes, which wraps it to a sample of the opposite sign.
	 * The value is quantised to {@link #validBits} and placed left-justified in its
	 * byte container, as the WAVE format stores a sample narrower than its container.
	 *
	 * <p>The quantised value is capped at the largest value {@link #validBits} can
	 * hold before it is shifted. Above 53 bits the scale's maximum rounds up to a
	 * power of two when held as a double, so full scale would otherwise reach the
	 * sign bit and be written as negative full scale.</p>
	 *
	 * @param value the normalized sample
	 * @return the integer sample value to write
	 */
	private long toSample(double value) {
		double clamped = Math.max(-1.0, Math.min(1.0, value));
		long maximum = validBits > 8 ? Long.MAX_VALUE >> (64 - validBits) : (1L << validBits) - 1;
		long quantised = Math.min(maximum, (long) (floatScale * (floatOffset + clamped)));
		return quantised << getPaddingBits();
	}

	/**
	 * Returns the number of unused low bits in each sample's byte container: zero
	 * when the bit depth is a whole number of bytes, and otherwise the zero bits a
	 * left-justified sample leaves below its value (four for 20-bit samples).
	 *
	 * @return the padding bits per sample
	 */
	public int getPaddingBits() {
		return 8 * bytesPerSample - validBits;
	}

	/**
	 * Reads a single sample value from the input buffer, refilling from the stream as needed.
	 *
	 * @return the raw sample value as a long
	 * @throws IOException if the input stream encounters an error or has insufficient data
	 */
	private long readSample() throws IOException {
		long val = 0;

		for (int b = 0; b < bytesPerSample; b++) {
			if (bufferPointer == bytesRead) {
				int read = iStream.read(buffer, 0, BUFFER_SIZE);
				if (read == -1) throw new IOException("Not enough data available");
				bytesRead = read;
				bufferPointer = 0;
			}

			int v = buffer[bufferPointer];
			if (b < bytesPerSample - 1 || bytesPerSample == 1) v &= 0xFF;
			val += (long) v << (b * 8);

			bufferPointer++;
		}

		return val;
	}

	/**
	 * Reads a single sample as a normalised value: an integer sample is scaled
	 * exactly as {@link #readHeader} prepared, and an IEEE-float sample is decoded
	 * from its bits without scaling, so a float sample of {@code k / 2^15} reads
	 * as the same value as a 16-bit integer sample of {@code k}.
	 *
	 * @return the normalised sample
	 * @throws IOException if the input stream encounters an error or has insufficient data
	 */
	private double readNormalisedSample() throws IOException {
		long bits = readSample();
		if (!floatingPoint) return floatOffset + (double) bits / floatScale;
		return bytesPerSample == Double.BYTES ? Double.longBitsToDouble(bits) : Float.intBitsToFloat((int) bits);
	}

	/**
	 * Checks that the file can be read through the integer frame readers.
	 *
	 * @throws IOException if the file is not open for reading or holds floating-point samples
	 */
	private void requireIntegerReading() throws IOException {
		if (readerState != ReaderState.READING) throw new IOException("Cannot read from WavFile instance");
		if (floatingPoint) {
			throw new IOException("Cannot read floating-point samples as integers; use a normalised readFrames");
		}
	}

	/**
	 * Reads frames into a flat int array, interleaving channels, starting at index 0.
	 *
	 * @param sampleBuffer   the buffer to receive interleaved integer samples
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(int[] sampleBuffer, int numFramesToRead) throws IOException {
		return readFrames(sampleBuffer, 0, numFramesToRead);
	}

	/**
	 * Reads frames into a flat int array, interleaving channels, starting at the given offset.
	 *
	 * @param sampleBuffer    the buffer to receive interleaved integer samples
	 * @param offset          the starting index in the buffer
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(int[] sampleBuffer, int offset, int numFramesToRead) throws IOException {
		requireIntegerReading();

		for (int f = 0; f < numFramesToRead; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) {
				sampleBuffer[offset] = (int) readSample();
				offset++;
			}

			frameCounter++;
		}

		return numFramesToRead;
	}

	/**
	 * Reads frames into a channel-indexed int array, starting at frame index 0.
	 *
	 * @param sampleBuffer    the buffer indexed as [channel][frame]
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(int[][] sampleBuffer, int numFramesToRead) throws IOException {
		return readFrames(sampleBuffer, 0, numFramesToRead);
	}

	/**
	 * Reads frames into a channel-indexed int array, starting at the given frame offset.
	 *
	 * @param sampleBuffer    the buffer indexed as [channel][frame]
	 * @param offset          the starting frame index in the buffer
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(int[][] sampleBuffer, int offset, int numFramesToRead) throws IOException {
		requireIntegerReading();

		for (int f = 0; f < numFramesToRead; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) sampleBuffer[c][offset] = (int) readSample();

			offset++;
			frameCounter++;
		}

		return numFramesToRead;
	}

	/**
	 * Writes frames from a flat int array, interleaving channels, starting at index 0.
	 *
	 * @param sampleBuffer    the interleaved integer samples to write
	 * @param numFramesToWrite the number of frames to write
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(int[] sampleBuffer, int numFramesToWrite) throws IOException {
		return writeFrames(sampleBuffer, 0, numFramesToWrite);
	}

	/**
	 * Writes frames from a flat int array, interleaving channels, starting at the given offset.
	 *
	 * @param sampleBuffer     the interleaved integer samples to write
	 * @param offset           the starting index in the buffer
	 * @param numFramesToWrite the number of frames to write
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(int[] sampleBuffer, int offset, int numFramesToWrite) throws IOException {
		if (readerState != ReaderState.WRITING) throw new IOException("Cannot write to WavFile instance");

		for (int f = 0; f < numFramesToWrite; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) {
				writeSample(sampleBuffer[offset]);
				offset++;
			}

			frameCounter++;
		}

		return numFramesToWrite;
	}

	/**
	 * Writes frames from a channel-indexed int array, starting at frame index 0.
	 *
	 * @param sampleBuffer     the samples indexed as [channel][frame]
	 * @param numFramesToWrite the number of frames to write
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(int[][] sampleBuffer, int numFramesToWrite) throws IOException {
		return writeFrames(sampleBuffer, 0, numFramesToWrite);
	}

	/**
	 * Writes frames from a channel-indexed int array, starting at the given frame offset.
	 *
	 * @param sampleBuffer     the samples indexed as [channel][frame]
	 * @param offset           the starting frame index in the buffer
	 * @param numFramesToWrite the number of frames to write
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(int[][] sampleBuffer, int offset, int numFramesToWrite) throws IOException {
		if (readerState != ReaderState.WRITING) throw new IOException("Cannot write to WavFile instance");

		for (int f = 0; f < numFramesToWrite; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) writeSample(sampleBuffer[c][offset]);

			offset++;
			frameCounter++;
		}

		return numFramesToWrite;
	}

	/**
	 * Reads frames into a flat long array, interleaving channels, starting at index 0.
	 *
	 * @param sampleBuffer    the buffer to receive interleaved long samples
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(long[] sampleBuffer, int numFramesToRead) throws IOException {
		return readFrames(sampleBuffer, 0, numFramesToRead);
	}

	/**
	 * Reads frames into a flat long array, interleaving channels, starting at the given offset.
	 *
	 * @param sampleBuffer    the buffer to receive interleaved long samples
	 * @param offset          the starting index in the buffer
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(long[] sampleBuffer, int offset, int numFramesToRead) throws IOException {
		requireIntegerReading();

		for (int f = 0; f < numFramesToRead; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) {
				sampleBuffer[offset] = readSample();
				offset++;
			}

			frameCounter++;
		}

		return numFramesToRead;
	}

	/**
	 * Reads frames into a channel-indexed long array, starting at frame index 0.
	 *
	 * @param sampleBuffer    the buffer indexed as [channel][frame]
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(long[][] sampleBuffer, int numFramesToRead) throws IOException {
		return readFrames(sampleBuffer, 0, numFramesToRead);
	}

	/**
	 * Reads frames into a channel-indexed long array, starting at the given frame offset.
	 *
	 * @param sampleBuffer    the buffer indexed as [channel][frame]
	 * @param offset          the starting frame index in the buffer
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(long[][] sampleBuffer, int offset, int numFramesToRead) throws IOException {
		requireIntegerReading();

		for (int f = 0; f < numFramesToRead; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) sampleBuffer[c][offset] = readSample();

			offset++;
			frameCounter++;
		}

		return numFramesToRead;
	}

	/**
	 * Writes frames from a flat long array, interleaving channels, starting at index 0.
	 *
	 * @param sampleBuffer     the interleaved long samples to write
	 * @param numFramesToWrite the number of frames to write
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(long[] sampleBuffer, int numFramesToWrite) throws IOException {
		return writeFrames(sampleBuffer, 0, numFramesToWrite);
	}

	/**
	 * Writes frames from a flat long array, interleaving channels, starting at the given offset.
	 *
	 * @param sampleBuffer     the interleaved long samples to write
	 * @param offset           the starting index in the buffer
	 * @param numFramesToWrite the number of frames to write
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(long[] sampleBuffer, int offset, int numFramesToWrite) throws IOException {
		if (readerState != ReaderState.WRITING) throw new IOException("Cannot write to WavFile instance");

		for (int f = 0; f < numFramesToWrite; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) {
				writeSample(sampleBuffer[offset]);
				offset++;
			}

			frameCounter++;
		}

		return numFramesToWrite;
	}

	/**
	 * Writes frames from a channel-indexed long array, starting at frame index 0.
	 *
	 * @param sampleBuffer     the samples indexed as [channel][frame]
	 * @param numFramesToWrite the number of frames to write
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(long[][] sampleBuffer, int numFramesToWrite) throws IOException {
		return writeFrames(sampleBuffer, 0, numFramesToWrite);
	}

	/**
	 * Writes frames from a channel-indexed long array, starting at the given frame offset.
	 *
	 * @param sampleBuffer     the samples indexed as [channel][frame]
	 * @param offset           the starting frame index in the buffer
	 * @param numFramesToWrite the number of frames to write
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(long[][] sampleBuffer, int offset, int numFramesToWrite) throws IOException {
		if (readerState != ReaderState.WRITING) throw new IOException("Cannot write to WavFile instance");

		for (int f = 0; f < numFramesToWrite; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) writeSample(sampleBuffer[c][offset]);

			offset++;
			frameCounter++;
		}

		return numFramesToWrite;
	}

	/**
	 * Reads frames as normalized doubles [-1.0, 1.0] into a flat array, starting at index 0.
	 *
	 * @param sampleBuffer    the buffer to receive interleaved normalized double samples
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(double[] sampleBuffer, int numFramesToRead) throws IOException {
		return readFrames(sampleBuffer, 0, numFramesToRead);
	}

	/**
	 * Reads frames as normalized doubles [-1.0, 1.0] into a flat array, starting at the given offset.
	 *
	 * @param sampleBuffer    the buffer to receive interleaved normalized double samples
	 * @param offset          the starting index in the buffer
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(double[] sampleBuffer, int offset, int numFramesToRead) throws IOException {
		if (readerState != ReaderState.READING) throw new IOException("Cannot read from WavFile instance");

		for (int f = 0; f < numFramesToRead; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) {
				sampleBuffer[offset] = readNormalisedSample();
				offset++;
			}

			frameCounter++;
		}

		return numFramesToRead;
	}

	/**
	 * Reads frames as normalized doubles [-1.0, 1.0] into a channel-major
	 * {@link DoubleBuffer} — the ByteBuffer-view form of ingest, where decoded
	 * samples land directly in a staging allocation instead of a host array.
	 * Channel {@code c}'s frame {@code f} is written at
	 * {@code c * channelStride + f}.
	 *
	 * @param sampleBuffer    the staging view receiving de-interleaved samples
	 * @param channelStride   the number of elements between consecutive channels
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(DoubleBuffer sampleBuffer, int channelStride, int numFramesToRead) throws IOException {
		if (readerState != ReaderState.READING) throw new IOException("Cannot read from WavFile instance");

		for (int f = 0; f < numFramesToRead; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) {
				sampleBuffer.put(c * channelStride + f,
						readNormalisedSample());
			}

			frameCounter++;
		}

		return numFramesToRead;
	}

	/**
	 * Reads frames as normalized floats [-1.0, 1.0] into a channel-major
	 * {@link FloatBuffer} — the ByteBuffer-view form of ingest for
	 * FP32 staging allocations. Channel {@code c}'s frame {@code f} is written
	 * at {@code c * channelStride + f}.
	 *
	 * @param sampleBuffer    the staging view receiving de-interleaved samples
	 * @param channelStride   the number of elements between consecutive channels
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(FloatBuffer sampleBuffer, int channelStride, int numFramesToRead) throws IOException {
		if (readerState != ReaderState.READING) throw new IOException("Cannot read from WavFile instance");

		for (int f = 0; f < numFramesToRead; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) {
				sampleBuffer.put(c * channelStride + f,
						(float) readNormalisedSample());
			}

			frameCounter++;
		}

		return numFramesToRead;
	}

	/**
	 * Reads frames as normalized doubles [-1.0, 1.0] into a channel-indexed array, starting at frame 0.
	 *
	 * @param sampleBuffer    the buffer indexed as [channel][frame]
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(double[][] sampleBuffer, int numFramesToRead) throws IOException {
		return readFrames(sampleBuffer, 0, numFramesToRead);
	}

	/**
	 * Reads frames as normalized doubles [-1.0, 1.0] into a channel-indexed array,
	 * starting at the given frame offset.
	 *
	 * @param sampleBuffer    the buffer indexed as [channel][frame]
	 * @param offset          the starting frame index in the buffer
	 * @param numFramesToRead the number of frames to read
	 * @return the number of frames actually read
	 * @throws IOException if the file is not open for reading
	 */
	public int readFrames(double[][] sampleBuffer, int offset, int numFramesToRead) throws IOException {
		if (readerState != ReaderState.READING) throw new IOException("Cannot read from WavFile instance");

		for (int f = 0; f < numFramesToRead; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) {
				sampleBuffer[c][offset] = readNormalisedSample();
			}

			offset++;
			frameCounter++;
		}

		return numFramesToRead;
	}

	/**
	 * Writes frames from a flat normalized double array, starting at index 0.
	 *
	 * @param sampleBuffer     the interleaved normalized double samples to write
	 * @param numFramesToWrite the number of frames to write
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(double[] sampleBuffer, int numFramesToWrite) throws IOException {
		return writeFrames(sampleBuffer, 0, numFramesToWrite);
	}

	/**
	 * Writes frames from a flat normalized double array, starting at the given offset.
	 *
	 * @param sampleBuffer     the interleaved normalized double samples to write
	 * @param offset           the starting index in the buffer
	 * @param numFramesToWrite the number of frames to write
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(double[] sampleBuffer, int offset, int numFramesToWrite) throws IOException {
		if (readerState != ReaderState.WRITING) throw new IOException("Cannot write to WavFile instance");

		for (int f = 0; f < numFramesToWrite; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) {
				writeSample(toSample(sampleBuffer[offset]));
				offset++;
			}

			frameCounter++;
		}

		return numFramesToWrite;
	}

	/**
	 * Writes all frames from a channel-indexed normalized double array.
	 *
	 * @param sampleBuffer the samples indexed as [channel][frame]; all frames are written
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(double[][] sampleBuffer) throws IOException {
		return writeFrames(sampleBuffer, sampleBuffer[0].length);
	}

	/**
	 * Writes frames from a channel-indexed normalized double array, starting at frame index 0.
	 *
	 * @param sampleBuffer     the samples indexed as [channel][frame]
	 * @param numFramesToWrite the number of frames to write
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(double[][] sampleBuffer, int numFramesToWrite) throws IOException {
		return writeFrames(sampleBuffer, 0, numFramesToWrite);
	}

	/**
	 * Writes an audio collection, shaped {@code [channels, frames]} or {@code [frames]} when there
	 * is one channel. This is how a collection produced on a device reaches a file: each channel is
	 * read with one bulk transfer rather than sample by sample.
	 *
	 * <p>What does not fit, and what is not laid out as it reads, are both refused rather than
	 * quietly accommodated. A collection with more frames than {@link #getFramesRemaining()} is
	 * rejected instead of having its tail dropped, because a caller who miscounted is better served
	 * by being told than by a short file; the {@code double[][]} overloads stop at capacity and
	 * report how far they got, and a caller who wants that can use them.</p>
	 *
	 * <p>A collection that reads its memory through a mapping — a permuted or otherwise reordered
	 * {@link TraversalPolicy}, or a {@link org.almostrealism.hardware.MemoryData#getMemOrdering()
	 * memory ordering} inherited from a delegate even when its outer shape is regular — is likewise
	 * rejected. Rearranging it here would mean walking the mapping on the host, one element at a
	 * time, to assemble an order the device can produce in a single pass, defeating this overload's
	 * bulk-transfer guarantee. The caller applies the reordering as a computation that writes a
	 * collection of its own shape, which does the rearranging in a kernel, and hands the result
	 * here. Wrapping the view in a provider and copying it into a destination does not work for
	 * this: {@link org.almostrealism.collect.computations.CollectionProvider#into(Object)} refuses
	 * a flat copy of a view for the same reason this method does.</p>
	 *
	 * @param audio the samples, in the range the file's bit depth can represent
	 * @return the number of frames written, which is every frame of the collection
	 * @throws IOException              if this file is not open for writing, or writing fails; the
	 *                                  state is checked before any sample is copied off the device
	 * @throws IllegalArgumentException if the collection's channel count does not match the file's,
	 *                                  if it has more frames than the file has room for, if its
	 *                                  shape is a view of other memory, or if its shape is neither
	 *                                  one- nor two-dimensional
	 */
	public int writeFrames(PackedCollection audio) throws IOException {
		if (readerState != ReaderState.WRITING) throw new IOException("Cannot write to WavFile instance");

		TraversalPolicy shape = audio.getShape();

		if (shape.getDimensions() < 1 || shape.getDimensions() > 2) {
			throw new IllegalArgumentException("Audio must be [channels, frames] or [frames], not " + shape);
		}

		int channels = shape.getDimensions() == 2 ? shape.length(0) : 1;
		int frames = shape.length(shape.getDimensions() - 1);

		if (channels != getNumChannels()) {
			throw new IllegalArgumentException("Audio has " + channels + " channel(s) but the file has "
					+ getNumChannels());
		}

		if (frames > getFramesRemaining()) {
			throw new IllegalArgumentException("Audio has " + frames + " frame(s) but the file has room for "
					+ getFramesRemaining());
		}

		if (!shape.isRegular() || audio.getMemOrdering() != null) {
			throw new IllegalArgumentException("Audio " + shape + " is a view of other memory; apply the " +
					"reordering as a computation that writes a collection of its own shape, then write that");
		}

		double[][] samples = new double[channels][];
		for (int c = 0; c < channels; c++) {
			samples[c] = audio.toArray(c * frames, frames);
		}

		return writeFrames(samples, frames);
	}

	/**
	 * Writes frames from a channel-indexed normalized double array, starting at the given offset.
	 *
	 * @param sampleBuffer     the samples indexed as [channel][frame]
	 * @param offset           the starting frame index in the buffer
	 * @param numFramesToWrite the number of frames to write
	 * @return the number of frames actually written
	 * @throws IOException if the file is not open for writing
	 */
	public int writeFrames(double[][] sampleBuffer, int offset, int numFramesToWrite) throws IOException {
		if (readerState != ReaderState.WRITING) throw new IOException("Cannot write to WavFile instance");

		for (int f = 0; f < numFramesToWrite; f++) {
			if (frameCounter == numFrames) return f;

			for (int c = 0; c < numChannels; c++) {
				writeSample(toSample(sampleBuffer[c][offset]));
			}

			offset++;
			frameCounter++;
		}

		return numFramesToWrite;
	}

	@Override
	public void close() throws IOException {
		// Close the input stream and set to null
		if (iStream != null) {
			iStream.close();
			iStream = null;
		}

		if (oStream != null) {
			// Write out anything still in the local buffer
			if (bufferPointer > 0) oStream.write(buffer, 0, bufferPointer);

			// If an extra byte is required for word alignment, add it to the end
			if (wordAlignAdjust) oStream.write(0);

			// Close the stream and set to null
			oStream.close();
			oStream = null;
		}

		// Flag that the stream is closed
		readerState = ReaderState.CLOSED;
	}

	/**
	 * Prints WAV file information to standard output.
	 */
	public void display() {
		display(System.out);
	}

	/**
	 * Prints WAV file information to the specified PrintStream.
	 *
	 * @param out the PrintStream to write to
	 */
	public void display(PrintStream out) {
		if (file != null) out.printf("File: %s\n", file);
		out.printf("Channels: %d, Frames: %d\n", numChannels, numFrames);
		out.printf("IO State: %s\n", readerState);
		out.printf("Sample Rate: %d, Block Align: %d\n", sampleRate, blockAlign);
		out.printf("Valid Bits: %d, Bytes per sample: %d\n", validBits, bytesPerSample);
	}
}
