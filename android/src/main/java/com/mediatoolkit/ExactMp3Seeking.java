package com.margelo.nitro.com.mediatoolkit;

import android.net.Uri;
import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.mp3.Mp3Extractor;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.List;
import java.util.Map;

/**
 * Seeks MP3 files on the device to the exact frame.
 *
 * <p>A VBR MP3's Xing header carries a 100-entry table of contents, each entry
 * 1/256 of the file, and Media3 seeks by it: in a long episode that lands
 * seconds from the time asked for, and the audio it lands on is labelled with
 * the time asked for, so everything timed by the transcript is off. For a local
 * file the table is hidden from the extractor, which then builds an exact index
 * from the frames as it reads (FLAG_ENABLE_INDEX_SEEKING); reading ahead on disk
 * is quick. Streams keep the table: indexing one would download everything up
 * to the seek point.
 */
@UnstableApi
public final class ExactMp3Seeking {
  private ExactMp3Seeking() {}

  /** {@code base}, with local VBR MP3s read by an exactly seeking extractor. */
  public static ExtractorsFactory wrap(ExtractorsFactory base) {
    return new ExtractorsFactory() {
      @Override
      public Extractor[] createExtractors() {
        return base.createExtractors();
      }

      @Override
      public Extractor[] createExtractors(Uri uri, Map<String, List<String>> responseHeaders) {
        String scheme = uri.getScheme();
        String path = uri.getPath();
        long tocFlags = (scheme == null || "file".equals(scheme)) && path != null ? tocFlagsPosition(new File(path)) : -1;
        if (tocFlags < 0) return base.createExtractors(uri, responseHeaders);
        return new Extractor[] {new TocHidingExtractor(new Mp3Extractor(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING), tocFlags)};
      }

      @Override
      public ExtractorsFactory experimentalSetTextTrackTranscodingEnabled(boolean enabled) {
        base.experimentalSetTextTrackTranscodingEnabled(enabled);
        return this;
      }

      @Override
      public ExtractorsFactory setSubtitleParserFactory(androidx.media3.extractor.text.SubtitleParser.Factory factory) {
        base.setSubtitleParserFactory(factory);
        return this;
      }
    };
  }

  private static final int[] BITRATES_V1 = {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320};
  private static final int[] BITRATES_V2 = {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160};

  /**
   * Where the byte holding the Xing header's "table of contents" flag is, or -1
   * when the file isn't an MP3 that Media3 would seek by its table.
   */
  static long tocFlagsPosition(File file) {
    if (!file.isFile()) return -1;
    try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
      byte[] b = new byte[10];
      long at = 0;
      // Skip ID3v2 tags, as Media3 does
      while (true) {
        in.seek(at);
        if (in.read(b, 0, 10) < 10) return -1;
        if (b[0] != 'I' || b[1] != 'D' || b[2] != '3') break;
        int size = ((b[6] & 0x7f) << 21) | ((b[7] & 0x7f) << 14) | ((b[8] & 0x7f) << 7) | (b[9] & 0x7f);
        at += 10 + size + ((b[5] & 0x10) != 0 ? 10 : 0);
      }
      // The first frame header, past any junk
      byte[] scan = new byte[65536];
      in.seek(at);
      int n = in.read(scan);
      for (int i = 0; i + 4 <= n; i++) {
        int h1 = scan[i + 1] & 0xff, h2 = scan[i + 2] & 0xff, h3 = scan[i + 3] & 0xff;
        if ((scan[i] & 0xff) != 0xff || (h1 & 0xe0) != 0xe0) continue;
        int version = (h1 >> 3) & 3; // 3 = MPEG-1, 2 = MPEG-2, 0 = MPEG-2.5
        int layer = (h1 >> 1) & 3; // 1 = layer III
        int bitrate = (h2 >> 4) & 0xf;
        if (version == 1 || layer != 1 || bitrate == 0 || bitrate == 15 || ((h2 >> 2) & 3) == 3) continue;
        boolean mono = ((h3 >> 6) & 3) == 3;
        int xing = (version & 1) != 0 ? (mono ? 21 : 36) : (mono ? 13 : 21);
        long tag = at + i + xing;
        byte[] x = new byte[8];
        in.seek(tag);
        if (in.read(x) < 8 || x[0] != 'X' || x[1] != 'i' || x[2] != 'n' || x[3] != 'g') return -1;
        // Frame count (1) for the duration, table of contents (4) to hide
        return (x[7] & 0x05) == 0x05 ? tag + 7 : -1;
      }
      return -1;
    } catch (IOException e) {
      return -1;
    }
  }

  /** The extractor, reading through an input that has the table's flag cleared. */
  private static final class TocHidingExtractor implements Extractor {
    private final Extractor extractor;
    private final long tocFlags;
    @Nullable private ExtractorInput input;
    @Nullable private TocHidingInput hiding;

    TocHidingExtractor(Extractor extractor, long tocFlags) {
      this.extractor = extractor;
      this.tocFlags = tocFlags;
    }

    private ExtractorInput hide(ExtractorInput input) {
      if (input != this.input || hiding == null) {
        this.input = input;
        hiding = new TocHidingInput(input, tocFlags);
      }
      return hiding;
    }

    @Override
    public boolean sniff(ExtractorInput input) throws IOException {
      return extractor.sniff(hide(input));
    }

    @Override
    public void init(ExtractorOutput output) {
      extractor.init(output);
    }

    @Override
    public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
      return extractor.read(hide(input), seekPosition);
    }

    @Override
    public void seek(long position, long timeUs) {
      extractor.seek(position, timeUs);
    }

    @Override
    public void release() {
      extractor.release();
    }

    @Override
    public Extractor getUnderlyingImplementation() {
      return extractor.getUnderlyingImplementation();
    }
  }

  private static final class TocHidingInput implements ExtractorInput {
    private final ExtractorInput input;
    private final long tocFlags;

    TocHidingInput(ExtractorInput input, long tocFlags) {
      this.input = input;
      this.tocFlags = tocFlags;
    }

    private void hide(byte[] buffer, int offset, long from, int length) {
      if (length > 0 && tocFlags >= from && tocFlags < from + length) buffer[offset + (int) (tocFlags - from)] &= ~0x04;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      long from = input.getPosition();
      int read = input.read(buffer, offset, length);
      hide(buffer, offset, from, read);
      return read;
    }

    @Override
    public boolean readFully(byte[] target, int offset, int length, boolean allowEndOfInput) throws IOException {
      long from = input.getPosition();
      boolean read = input.readFully(target, offset, length, allowEndOfInput);
      if (read) hide(target, offset, from, length);
      return read;
    }

    @Override
    public void readFully(byte[] target, int offset, int length) throws IOException {
      long from = input.getPosition();
      input.readFully(target, offset, length);
      hide(target, offset, from, length);
    }

    @Override
    public int peek(byte[] target, int offset, int length) throws IOException {
      long from = input.getPeekPosition();
      int peeked = input.peek(target, offset, length);
      hide(target, offset, from, peeked);
      return peeked;
    }

    @Override
    public boolean peekFully(byte[] target, int offset, int length, boolean allowEndOfInput) throws IOException {
      long from = input.getPeekPosition();
      boolean peeked = input.peekFully(target, offset, length, allowEndOfInput);
      if (peeked) hide(target, offset, from, length);
      return peeked;
    }

    @Override
    public void peekFully(byte[] target, int offset, int length) throws IOException {
      long from = input.getPeekPosition();
      input.peekFully(target, offset, length);
      hide(target, offset, from, length);
    }

    @Override
    public int skip(int length) throws IOException {
      return input.skip(length);
    }

    @Override
    public boolean skipFully(int length, boolean allowEndOfInput) throws IOException {
      return input.skipFully(length, allowEndOfInput);
    }

    @Override
    public void skipFully(int length) throws IOException {
      input.skipFully(length);
    }

    @Override
    public boolean advancePeekPosition(int length, boolean allowEndOfInput) throws IOException {
      return input.advancePeekPosition(length, allowEndOfInput);
    }

    @Override
    public void advancePeekPosition(int length) throws IOException {
      input.advancePeekPosition(length);
    }

    @Override
    public void resetPeekPosition() {
      input.resetPeekPosition();
    }

    @Override
    public long getPeekPosition() {
      return input.getPeekPosition();
    }

    @Override
    public long getPosition() {
      return input.getPosition();
    }

    @Override
    public long getLength() {
      return input.getLength();
    }

    @Override
    public <E extends Throwable> void setRetryPosition(long position, E e) throws E {
      input.setRetryPosition(position, e);
    }
  }
}
