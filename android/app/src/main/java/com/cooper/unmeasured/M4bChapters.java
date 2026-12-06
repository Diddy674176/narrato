package com.cooper.unmeasured;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the chapter list inside an M4B/M4A/MP4 audiobook: the Nero "chpl" list, or else the
 * QuickTime chapter text track that ffmpeg and most audiobook tools write.
 */
final class M4bChapters {
    static final class Mark { final String name; final double start; Mark(String n, double s) { name = n; start = s; } }

    private M4bChapters() { }

    static List<Mark> read(Context c, Uri uri) {
        try (ParcelFileDescriptor pfd = c.getContentResolver().openFileDescriptor(uri, "r");
             FileInputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            return read(in.getChannel());
        } catch (Exception ignored) { }
        return null;
    }

    static List<Mark> read(FileChannel ch) {
        try {
            long size = ch.size(), pos = 0;
            while (pos + 8 <= size) {
                long[] h = header(ch, pos);
                if (h == null) break;
                long boxSize = h[0], hdr = h[1];
                String type = typeAt(ch, pos + 4);
                if (boxSize < hdr || pos + boxSize > size) break;
                if (type.equals("moov") && boxSize < 64L * 1024 * 1024) {
                    ByteBuffer moov = ByteBuffer.allocate((int) (boxSize - hdr));
                    ch.read(moov, pos + hdr);
                    moov.flip();
                    List<Mark> m = fromChpl(moov);
                    if (m.size() < 2) m = fromTextTrack(moov, ch);
                    return m.size() >= 2 ? m : null;
                }
                pos += boxSize;
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static long[] header(FileChannel ch, long pos) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(16);
        ch.read(b, pos);
        b.flip();
        if (b.remaining() < 8) return null;
        long s = b.getInt(0) & 0xffffffffL;
        if (s == 1) return b.remaining() >= 16 ? new long[]{b.getLong(8), 16} : null;
        if (s == 0) s = ch.size() - pos;
        return new long[]{s, 8};
    }

    private static String typeAt(FileChannel ch, long pos) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(4);
        ch.read(b, pos);
        return new String(b.array(), StandardCharsets.ISO_8859_1);
    }

    /** Child boxes of buf[start, end) as {type, contentStart, end}. */
    private static List<Object[]> kids(ByteBuffer buf, int start, int end) {
        List<Object[]> out = new ArrayList<>();
        int p = start;
        while (p + 8 <= end) {
            long s = buf.getInt(p) & 0xffffffffL;
            int hdr = 8;
            if (s == 1 && p + 16 <= end) { s = buf.getLong(p + 8); hdr = 16; }
            if (s == 0) s = end - p;
            if (s < hdr || p + s > end) break;
            byte[] t = new byte[4];
            for (int i = 0; i < 4; i++) t[i] = buf.get(p + 4 + i);
            out.add(new Object[]{new String(t, StandardCharsets.ISO_8859_1), p + hdr, (int) (p + s)});
            p += (int) s;
        }
        return out;
    }

    private static Object[] find(ByteBuffer b, int start, int end, String type) {
        for (Object[] k : kids(b, start, end)) if (k[0].equals(type)) return k;
        return null;
    }

    private static List<Mark> fromChpl(ByteBuffer moov) {
        List<Mark> out = new ArrayList<>();
        Object[] udta = find(moov, 0, moov.limit(), "udta");
        if (udta == null) return out;
        Object[] chpl = find(moov, (int) udta[1], (int) udta[2], "chpl");
        if (chpl == null) return out;
        int p = (int) chpl[1], end = (int) chpl[2];
        int version = moov.get(p) & 0xff;
        p += 4;
        if (version == 1) p += 4;  // reserved
        int n = moov.get(p) & 0xff;
        p += 1;
        for (int i = 0; i < n && p + 9 <= end; i++) {
            long t = moov.getLong(p);  // 100-nanosecond units
            int len = moov.get(p + 8) & 0xff;
            if (p + 9 + len > end) break;
            byte[] s = new byte[len];
            for (int j = 0; j < len; j++) s[j] = moov.get(p + 9 + j);
            out.add(new Mark(new String(s, StandardCharsets.UTF_8).trim(), t / 1e7));
            p += 9 + len;
        }
        return out;
    }

    private static List<Mark> fromTextTrack(ByteBuffer moov, FileChannel file) throws Exception {
        List<Mark> out = new ArrayList<>();
        for (Object[] trak : kids(moov, 0, moov.limit())) {
            if (!trak[0].equals("trak")) continue;
            Object[] mdia = find(moov, (int) trak[1], (int) trak[2], "mdia");
            if (mdia == null) continue;
            Object[] hdlr = find(moov, (int) mdia[1], (int) mdia[2], "hdlr");
            Object[] mdhd = find(moov, (int) mdia[1], (int) mdia[2], "mdhd");
            if (hdlr == null || mdhd == null) continue;
            byte[] ht = new byte[4];
            for (int i = 0; i < 4; i++) ht[i] = moov.get((int) hdlr[1] + 8 + i);
            String handler = new String(ht, StandardCharsets.ISO_8859_1);
            if (!handler.equals("text") && !handler.equals("sbtl")) continue;
            int mp = (int) mdhd[1];
            long timescale = moov.get(mp) == 1 ? moov.getInt(mp + 20) & 0xffffffffL : moov.getInt(mp + 12) & 0xffffffffL;
            Object[] minf = find(moov, (int) mdia[1], (int) mdia[2], "minf");
            if (minf == null || timescale == 0) continue;
            Object[] stbl = find(moov, (int) minf[1], (int) minf[2], "stbl");
            if (stbl == null) continue;
            int s0 = (int) stbl[1], s1 = (int) stbl[2];
            Object[] stts = find(moov, s0, s1, "stts"), stsz = find(moov, s0, s1, "stsz"),
                    stco = find(moov, s0, s1, "stco"), co64 = find(moov, s0, s1, "co64"), stsc = find(moov, s0, s1, "stsc");
            if (stts == null || stsz == null || (stco == null && co64 == null)) continue;
            // sample start times
            List<Long> starts = new ArrayList<>();
            int p = (int) stts[1] + 4, n = moov.getInt(p); p += 4;
            long t = 0;
            for (int i = 0; i < n; i++) {
                int count = moov.getInt(p), delta = moov.getInt(p + 4); p += 8;
                for (int k = 0; k < count && starts.size() < 2000; k++) { starts.add(t); t += delta & 0xffffffffL; }
            }
            // sample sizes
            p = (int) stsz[1] + 4;
            int fixed = moov.getInt(p), count = moov.getInt(p + 4); p += 8;
            List<Integer> sizes = new ArrayList<>();
            for (int i = 0; i < count && i < 2000; i++) sizes.add(fixed != 0 ? fixed : moov.getInt(p + 4 * i));
            // chunk offsets, then sample offsets (samples follow each other inside a chunk)
            List<Long> chunks = new ArrayList<>();
            if (stco != null) { p = (int) stco[1] + 4; int c = moov.getInt(p); p += 4; for (int i = 0; i < c; i++) chunks.add(moov.getInt(p + 4 * i) & 0xffffffffL); }
            else { p = (int) co64[1] + 4; int c = moov.getInt(p); p += 4; for (int i = 0; i < c; i++) chunks.add(moov.getLong(p + 8 * i)); }
            List<int[]> runs = new ArrayList<>();  // {firstChunk(1-based), samplesPerChunk}
            if (stsc != null) { p = (int) stsc[1] + 4; int c = moov.getInt(p); p += 4; for (int i = 0; i < c; i++) runs.add(new int[]{moov.getInt(p + 12 * i), moov.getInt(p + 12 * i + 4)}); }
            if (runs.isEmpty()) runs.add(new int[]{1, 1});
            List<Long> offsets = new ArrayList<>();
            int sample = 0;
            for (int ci = 0; ci < chunks.size() && sample < sizes.size(); ci++) {
                int per = 1;
                for (int[] r : runs) if (ci + 1 >= r[0]) per = r[1];
                long off = chunks.get(ci);
                for (int k = 0; k < per && sample < sizes.size(); k++) { offsets.add(off); off += sizes.get(sample++); }
            }
            int m = Math.min(starts.size(), Math.min(sizes.size(), offsets.size()));
            for (int i = 0; i < m; i++) {
                int sz = sizes.get(i);
                if (sz < 2 || sz > 4096) continue;
                ByteBuffer b = ByteBuffer.allocate(sz);
                file.read(b, offsets.get(i));
                int len = Math.min(((b.get(0) & 0xff) << 8) | (b.get(1) & 0xff), sz - 2);
                String name = new String(b.array(), 2, Math.max(0, len), StandardCharsets.UTF_8).trim();
                out.add(new Mark(name.isEmpty() ? "Chapter " + (i + 1) : name, starts.get(i) / (double) timescale));
            }
            if (out.size() >= 2) return out;
            out.clear();
        }
        return out;
    }
}
