package com.google.android.exoplayer2.source.sabr;

import android.net.Uri;
import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.extractor.ChunkIndex;
import com.google.android.exoplayer2.upstream.Allocation;
import com.google.android.exoplayer2.upstream.DataSource;
import com.google.android.exoplayer2.upstream.DataSpec;
import com.google.android.exoplayer2.upstream.DefaultAllocator;
import com.google.android.exoplayer2.upstream.TransferListener;
import com.google.android.exoplayer2.util.Log;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Asks for the next segments of a video (not a live stream's, see SabrLivePrefetcher) while the player loads the ones before, as long as
 * one response at a time is too slow for it. An edge sends what it hasn't cached, as of a rarely watched video, in blocks of 2 MiB, one
 * every 0.5 to 1 s: 20 to 28 Mbit/s however fast the connection is (2026-12-20), less than a demanding 4K60 scene needs, and the playback
 * stalled. Each connection is paced on its own, so two responses at a time add up if they don't share one (see ExoMediaSourceFactory).
 * A third brought nothing more in a simulation with the scenes of 40 videos (2026-12-22).<br/>
 * When the connection itself is the limit they don't add up, and the segment needed first only comes later. So it's tried, and goes on if
 * the two came faster than one alone (see Speed). Once it's clear that they don't, the one asked for ahead waits for the player's own.<br/>
 * The segments are big (10 to 25 MB): the player reads a response while it's still coming, and what's read is freed.<br/>
 * Used on the playback thread.
 */
final class SabrVodPrefetcher {
    private static final String TAG = SabrVodPrefetcher.class.getSimpleName();
    /**
     * Only a response that begins less than this after the playback position, or less than the player's own buffer size if that's shorter
     * (see DefaultSabrChunkSource#setMaxBufferMs), is asked for. It's the player's default buffer size.
     */
    static final long MAX_AHEAD_US = 30_000_000;
    /**
     * A response is read until there's more than this much media after the time asked for, in whole segments. Of a video with segments of
     * exactly 5 s, it's two. That's all the server sent till 2026-12-22. From the day after, it sent 17 to 22 s in most sessions: such a
     * response is ended early (see SabrStream#setResponseEndMs), else it would hold what's asked for ahead too.
     */
    static final long RESPONSE_DURATION_US = 5_000_000;
    /**
     * One response at a time is plenty when it comes this many times faster than the video plays, at up to twice the speed
     */
    private static final int PLENTY = 2;
    /**
     * Two responses at a time have to come this many times faster than one: 1.25 to 2.6 times when each is paced, 0.8 to 1.14 times when the
     * connection is the limit (2026-12-20)
     */
    private static final float MIN_GAIN = 1.2f;
    /**
     * The first response after a start or a seek is too slow when it comes less than this many times faster than the video plays: the
     * next one is asked for while it loads. Not at PLENTY: two at a time would only delay the first picture of a video that comes fast.
     */
    private static final float START_MARGIN = 1.3f;
    /**
     * As MIN_GAIN, over the first response's speed, which is 60 to 75% of a later one's as the device is busy then: 2.4 to 2.8 times when
     * each is paced (2026-12-25), at most 1.7 times when the connection is the limit
     */
    private static final float MIN_START_GAIN = 1.8f;
    /**
     * Below it, two at a time clearly only share the connection: 97% of paced ones are above after 2 s (in a simulation). In between it's
     * decided once one alone was measured.
     */
    private static final float MAX_SHARED_START_GAIN = 1.5f;
    /**
     * After two at a time didn't come faster, or after a response asked for ahead that failed or wasn't needed (see dataSourceFor)
     */
    private static final long PAUSE_MS = 300_000;
    /**
     * A speed is known after this long, and is about the last 5 to 10 s: the blocks come unevenly
     */
    private static final long MIN_MEASURED_MS = 2_000;
    private static final long MAX_MEASURED_MS = 10_000;
    private static final int BLOCK_BYTES = 64 * 1024;
    /**
     * Of a response, not read yet: at most this much is kept, or a quarter of the heap's free part. Then its load waits (see MAX_HOLD_MS).
     * It's on top of the player's buffer, which holds 30 s whatever their size (see
     * DefaultLoadControl#DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS): 150 MB of a scene of 40 Mbit/s.
     */
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    /**
     * Read blocks kept for the next ones. At 8 MB/s new ones kept the garbage collector, and so the TV, busy (2026-12-20).
     */
    private static final int MAX_FREE_BYTES = 8 * 1024 * 1024;
    /**
     * A load waits for the player to read this long at most: its own response takes 10 to 15 s, up to 25 s in the most demanding scenes,
     * while an easy scene after it is there in 5 s. A paused player's buffer is full, and the server wouldn't keep the connection.
     */
    private static final long MAX_HOLD_MS = 40_000;
    /**
     * How often a response that lets the player's own go first looks whether that's loaded
     */
    private static final long TURN_CHECK_MS = 100;
    /**
     * The player waits for the next bytes of a response asked for ahead at most this long: a read times out after 4 s (see
     * ExoMediaSourceFactory)
     */
    private static final long WAIT_MS = 5_000;
    private final DataSource.Factory dataSourceFactory;
    @Nullable private final TransferListener transferListener;
    private final DefaultAllocator allocator = new DefaultAllocator(true, BLOCK_BYTES);
    private final Speed speed = new Speed();
    private int itag = -1;
    /**
     * Asked for ahead, and the one the player's last request was given
     */
    @Nullable private Fetch next;
    @Nullable private Fetch current;
    /**
     * Of the last start or seek, null once it's over (see clear)
     */
    @Nullable private Object start;

    SabrVodPrefetcher(DataSource.Factory dataSourceFactory, @Nullable TransferListener transferListener) {
        this.dataSourceFactory = dataSourceFactory;
        this.transferListener = transferListener;
    }

    /**
     * The player's request for a segment: served by the response asked for ahead, if it begins with it
     *
     * @param upstream asked when there's none, or when it failed
     */
    synchronized DataSource dataSourceFor(int itag, long sequenceNumber, DataSource upstream) {
        if (itag != this.itag) {
            clear(); // another format
        }

        current = null;
        start = null;

        if (next != null && next.sequenceNumber <= sequenceNumber) {
            if (next.sequenceNumber == sequenceNumber) {
                current = next;
            } else {
                // The response before wasn't ended where this one begins (see SabrStream#setResponseEndMs): don't load segments twice
                Log.w(TAG, "Segment " + next.sequenceNumber + " asked for ahead isn't needed");
                next.cancel();
                speed.pause();
            }

            next = null;
        }

        if (current == null && next == null) {
            allocator.reset(); // nothing is asked for ahead any more, or not yet
        }

        DataSource metered = new MeteredDataSource(upstream, speed, false);

        return current != null ? new PrefetchedDataSource(current, metered) : metered;
    }

    /**
     * The player's first request after a start or a seek, which nothing asked for ahead is for (see clear)
     *
     * @param videoBitrate what the next segments need (see getBitrate)
     * @param prefetch asks for the response after it, on the chunk's loading thread, once it's found to come too slowly (see isStart).
     * Returns false to be run again before the next read.
     */
    synchronized DataSource dataSourceForStart(DataSource upstream, long videoBitrate, StartPrefetch prefetch) {
        Object start = new Object();
        this.start = start;
        speed.clearStart();

        return new SabrLivePrefetcher.FirstSegmentDataSource(new MeteredDataSource(upstream, speed, true),
                () -> speed.isStartSlow(videoBitrate) && prefetch.run(start));
    }

    interface StartPrefetch {
        /**
         * @param start see SabrVodPrefetcher#isStart
         * @return whether it's done
         */
        boolean run(Object start);
    }

    /**
     * @return whether the player still loads this start's response: its thread may go on for a moment after another seek
     */
    synchronized boolean isStart(Object start) {
        return start == this.start;
    }

    /**
     * @param videoBitrate what the next segments need (see getBitrate)
     * @param bufferedUs the media the player has loaded past the playback position
     * @return whether to ask for the response after the player's own
     */
    synchronized boolean isNeeded(long videoBitrate, long bufferedUs) {
        return next == null && speed.isPrefetchNeeded(videoBitrate, bufferedUs);
    }

    /**
     * @param videoBitrate what the next segments need (see getBitrate)
     * @return whether the player's own response ends after RESPONSE_DURATION_US though nothing is asked for ahead: it's decided again then,
     * not after the 22 s it may hold. Not when one at a time is plenty, or two didn't come faster: each request takes a round trip.
     */
    synchronized boolean isDecidedSoon(long videoBitrate) {
        return speed.isDecidedSoon(videoBitrate);
    }

    /**
     * @return the first segment of the response asked for ahead, -1 for none
     */
    synchronized long getNextSequenceNumber() {
        return next != null ? next.sequenceNumber : -1;
    }

    /**
     * Asks for the response that begins with the segment
     *
     * @param dataSpec the request for it (see SabrManifest#createLiveRequestAfter)
     * @param size about how much of it the player will read, in bytes: the rest is only loaded if the player goes on reading
     */
    synchronized void prefetch(int itag, long sequenceNumber, DataSpec dataSpec, long size) {
        DataSource dataSource = dataSourceFactory.createDataSource();

        if (transferListener != null) {
            dataSource.addTransferListener(transferListener); // what's fetched counts in the bandwidth estimate
        }

        Runtime runtime = Runtime.getRuntime();
        long freeBytes = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory());
        long maxBytes = Math.min(size + size / 50 + BLOCK_BYTES, MAX_BYTES); // the parts' headers come on top
        Fetch fetch = new Fetch(sequenceNumber, Math.min(maxBytes, freeBytes / 4), allocator);
        this.itag = itag;
        next = fetch;
        allocator.setTargetBufferSize(MAX_FREE_BYTES);
        Thread thread = new Thread(() -> fetch.load(dataSource, dataSpec, speed), TAG);
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * A seek, another format, another session or media network, or the end of the playback: what's asked for ahead won't be read. Nor will
     * the player's last one: a load canceled before it began never closes its data source.
     */
    synchronized void clear() {
        if (current != null) {
            current.cancel();
            current = null;
        }

        if (next != null) {
            next.cancel();
            next = null;
        }

        start = null;
        allocator.reset();
        itag = -1;
    }

    /**
     * @param segmentIndex the first segment of a response, asked for by its start
     * @return the first segment of the response after it, the index's length when there's none. It isn't guessed: a response that holds
     * more ends there for the player.
     */
    static int getNextResponseIndex(ChunkIndex index, int segmentIndex) {
        if (segmentIndex >= index.length) {
            return index.length;
        }

        long endUs = index.timesUs[segmentIndex] + RESPONSE_DURATION_US;

        while (segmentIndex < index.length && index.timesUs[segmentIndex] + index.durationsUs[segmentIndex] <= endUs) {
            segmentIndex++;
        }

        return Math.min(segmentIndex + 1, index.length);
    }

    /**
     * @return the size of the response that begins with the segment, as far as the player reads it, in bytes
     */
    static long getResponseSize(ChunkIndex index, int segmentIndex) {
        long size = 0;

        for (int i = segmentIndex, end = getNextResponseIndex(index, segmentIndex); i < end; i++) {
            size += index.sizes[i];
        }

        return size;
    }

    /**
     * @return what the next MAX_AHEAD_US from the segment on need, in bits per second: scenes differ by several times the format's average
     */
    static long getBitrate(ChunkIndex index, int segmentIndex) {
        long bytes = 0;
        long durationUs = 0;

        for (int i = segmentIndex; i < index.length && durationUs < MAX_AHEAD_US; i++) {
            bytes += index.sizes[i];
            durationUs += index.durationsUs[i];
        }

        return durationUs > 0 ? bytes * 8 * C.MICROS_PER_SECOND / durationUs : 0;
    }

    /**
     * How fast the track's responses come in total: while one loads, and while two do
     */
    @VisibleForTesting
    static final class Speed {
        private final Rate one = new Rate();
        private final Rate two = new Rate();
        /**
         * The first response after a start or a seek alone: the device is busy then and reads it slower than it comes
         */
        private final Rate start = new Rate();
        @Nullable private Object startSource;
        private int loadingCount;
        private long updatedMs;
        private long pausedUntilMs;

        private static final class Rate {
            private long bytes;
            private long durationMs;

            void add(long bytes, long durationMs) {
                this.bytes += bytes;
                this.durationMs += durationMs;

                if (this.durationMs > MAX_MEASURED_MS) { // what's older counts less and less
                    this.bytes /= 2;
                    this.durationMs /= 2;
                }
            }

            /**
             * @return in bits per second, 0 for not known
             */
            long getBitrate() {
                return durationMs >= MIN_MEASURED_MS ? bytes * 8_000 / durationMs : 0;
            }

            void clear() {
                bytes = 0;
                durationMs = 0;
            }
        }

        synchronized void onStart() {
            onRead(0);
            loadingCount++;
        }

        synchronized void onRead(int bytes) {
            long nowMs = SystemClock.elapsedRealtime();

            if (loadingCount > 0) {
                (loadingCount > 1 ? two : startSource != null ? start : one).add(bytes, nowMs - updatedMs);
            }

            updatedMs = nowMs;
        }

        synchronized void onEnd() {
            onRead(0);
            loadingCount--;
        }

        synchronized void clearStart() {
            start.clear();
        }

        /**
         * @param source loads the first response after a start or a seek from now on
         */
        synchronized void onStartBegan(Object source) {
            onRead(0);
            startSource = source;
        }

        synchronized void onStartEnded(Object source) {
            if (source == startSource) { // not another seek's already
                onRead(0);
                startSource = null;
            }
        }

        /**
         * See SabrVodPrefetcher#dataSourceForStart
         */
        synchronized boolean isStartSlow(long videoBitrate) {
            long startBitrate = start.getBitrate();

            return startBitrate != 0 && startBitrate < videoBitrate * START_MARGIN && SystemClock.elapsedRealtime() >= pausedUntilMs;
        }

        /**
         * Nothing is asked for ahead for a while
         */
        synchronized void pause() {
            pausedUntilMs = SystemClock.elapsedRealtime() + PAUSE_MS;
        }

        /**
         * See SabrVodPrefetcher#isNeeded
         */
        synchronized boolean isPrefetchNeeded(long videoBitrate, long bufferedUs) {
            long oneBitrate = one.getBitrate();
            long twoBitrate = two.getBitrate();

            if (oneBitrate == 0) {
                // Two at a time since the start: it goes on if they add up. Else one alone is measured first.
                long startBitrate = start.getBitrate();

                return startBitrate != 0 && twoBitrate >= startBitrate * MIN_START_GAIN && twoBitrate / 2 < videoBitrate * PLENTY
                        && SystemClock.elapsedRealtime() >= pausedUntilMs;
            }

            if (oneBitrate >= videoBitrate * PLENTY || SystemClock.elapsedRealtime() < pausedUntilMs) {
                return false;
            }

            if (twoBitrate == 0) {
                // It's tried if the player's own comes in time even when they only take from each other. Or when one at a time is slower than
                // the video plays: the playback will stall anyway.
                return oneBitrate < videoBitrate || bufferedUs >= 2 * RESPONSE_DURATION_US * videoBitrate / oneBitrate;
            }

            if (twoBitrate < oneBitrate * MIN_GAIN) {
                two.clear(); // tried again after the pause
                pause();
                return false;
            }

            return true;
        }

        /**
         * @return whether the two that load now only take from each other: the segment needed first comes later, for nothing. On a connection
         * of 22 Mbit/s, stalls took 2 to 4 s longer (2026-12-25), and after long ones the app loads the video again.
         */
        synchronized boolean isShared() {
            long oneBitrate = one.getBitrate();
            long twoBitrate = two.getBitrate();

            return loadingCount > 1 && twoBitrate != 0
                    && twoBitrate < (oneBitrate != 0 ? oneBitrate * MIN_GAIN : start.getBitrate() * MAX_SHARED_START_GAIN);
        }

        synchronized boolean isLoading() {
            return loadingCount > 0;
        }

        /**
         * See SabrVodPrefetcher#isDecidedSoon
         */
        synchronized boolean isDecidedSoon(long videoBitrate) {
            return one.getBitrate() < videoBitrate * PLENTY && SystemClock.elapsedRealtime() >= pausedUntilMs;
        }
    }

    private static final class MeteredDataSource implements DataSource {
        private final DataSource upstream;
        private final Speed speed;
        private final boolean isStart;
        private boolean isLoading;

        /**
         * @param isStart the first response after a start or a seek
         */
        MeteredDataSource(DataSource upstream, Speed speed, boolean isStart) {
            this.upstream = upstream;
            this.speed = speed;
            this.isStart = isStart;
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            upstream.addTransferListener(transferListener);
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            long length = upstream.open(dataSpec);
            if (isStart) {
                speed.onStartBegan(this);
            }
            speed.onStart();
            isLoading = true;

            return length;
        }

        @Override
        public int read(byte[] buffer, int offset, int readLength) throws IOException {
            int read = upstream.read(buffer, offset, readLength);

            if (read == C.RESULT_END_OF_INPUT) {
                onEnd();
            } else if (isLoading) {
                speed.onRead(read);
            }

            return read;
        }

        private void onEnd() {
            if (isLoading) {
                isLoading = false;
                speed.onEnd();
                if (isStart) {
                    speed.onStartEnded(this);
                }
            }
        }

        @Nullable
        @Override
        public Uri getUri() {
            return upstream.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return upstream.getResponseHeaders();
        }

        @Override
        public void close() throws IOException {
            onEnd();
            upstream.close();
        }
    }

    /**
     * A response asked for ahead, read once, while it comes
     */
    @VisibleForTesting
    static final class Fetch {
        final long sequenceNumber;
        private final long maxBytes;
        private final DefaultAllocator allocator;
        /**
         * What wasn't read yet
         */
        private final ArrayDeque<Allocation> blocks = new ArrayDeque<>();
        private long size;
        private long position;
        /**
         * The player's request was given it
         */
        private boolean isAsked;
        private boolean isDone;
        private boolean isCanceled;
        @Nullable private IOException error;

        Fetch(long sequenceNumber, long maxBytes, DefaultAllocator allocator) {
            this.sequenceNumber = sequenceNumber;
            this.maxBytes = maxBytes;
            this.allocator = allocator;
        }

        void load(DataSource upstream, DataSpec dataSpec, Speed speed) {
            DataSource dataSource = new MeteredDataSource(upstream, speed, false);
            long startMs = SystemClock.elapsedRealtime();
            IOException failure = null;

            try {
                dataSource.open(dataSpec);
                byte[] buffer = new byte[BLOCK_BYTES];
                int read;

                while (!isCanceled() && (read = dataSource.read(buffer, 0, buffer.length)) != C.RESULT_END_OF_INPUT) {
                    append(buffer, read);

                    if (isFull()) {
                        speed.onEnd(); // it isn't loading while it waits
                        awaitRoom();
                        speed.onStart();
                    } else if (!isAsked() && speed.isShared()) {
                        speed.onEnd();
                        awaitTurn(speed);
                        speed.onStart();
                    }
                }

                Log.d(TAG, "Segment " + sequenceNumber + ": " + size + " bytes in "
                        + (SystemClock.elapsedRealtime() - startMs) + " ms" + (isCanceled() ? ", canceled" : ""));
            } catch (IOException | RuntimeException | OutOfMemoryError e) { // the thread's end would be the app's
                failure = e instanceof IOException ? (IOException) e : new IOException(e);
                Log.w(TAG, "Segment " + sequenceNumber + " failed: " + e);
                if (!isCanceled()) {
                    speed.pause(); // the next ones would fail too
                }
            } finally {
                try {
                    dataSource.close();
                } catch (IOException ignored) {
                    // read already
                }

                finish(failure);
            }
        }

        @VisibleForTesting
        synchronized void append(byte[] data, int length) {
            for (int copied = 0; copied < length && !isCanceled; ) {
                int blockOffset = (int) (size % BLOCK_BYTES);

                if (blockOffset == 0) {
                    blocks.addLast(allocator.allocate());
                }

                int count = Math.min(length - copied, BLOCK_BYTES - blockOffset);
                System.arraycopy(data, copied, blocks.getLast().data, blockOffset, count);
                copied += count;
                size += count;
            }

            notifyAll();
        }

        private synchronized boolean isFull() {
            return size - position >= maxBytes && !isCanceled;
        }

        /**
         * Till the player has read some of it. If it doesn't, it asks itself later.
         */
        private synchronized void awaitRoom() {
            long endMs = SystemClock.elapsedRealtime() + MAX_HOLD_MS;

            try {
                for (long leftMs = MAX_HOLD_MS; isFull() && leftMs > 0; leftMs = endMs - SystemClock.elapsedRealtime()) {
                    wait(leftMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            if (isFull()) {
                cancel();
            }
        }

        private synchronized boolean isAsked() {
            return isAsked;
        }

        /**
         * Till the player's own response is loaded, or the player reads this one. What came is kept.
         */
        private synchronized void awaitTurn(Speed speed) {
            long endMs = SystemClock.elapsedRealtime() + MAX_HOLD_MS;

            try {
                while (!isAsked && !isCanceled && speed.isLoading() && SystemClock.elapsedRealtime() < endMs) {
                    wait(TURN_CHECK_MS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @VisibleForTesting
        synchronized void finish(@Nullable IOException failure) {
            error = failure;
            isDone = true;
            notifyAll();
        }

        /**
         * Won't be read (any more): its memory is freed. The chunks live till they are played, and their data sources with them.
         */
        synchronized void cancel() {
            isCanceled = true;

            for (Allocation block : blocks) {
                allocator.release(block);
            }

            blocks.clear();
            allocator.trim();
            notifyAll();
        }

        private synchronized boolean isCanceled() {
            return isCanceled;
        }

        /**
         * Waits for the first bytes
         *
         * @return false when it failed (also halfway) or nothing came in time: nothing was read yet, so the player can ask itself
         */
        synchronized boolean awaitStart() throws InterruptedIOException {
            isAsked = true;
            notifyAll();
            awaitBytes();

            return size > position && error == null && !isCanceled;
        }

        /**
         * @return the bytes read, RESULT_END_OF_INPUT at the response's end
         */
        synchronized int read(byte[] buffer, int offset, int readLength) throws IOException {
            awaitBytes();

            if (isCanceled) {
                throw new InterruptedIOException("Segment " + sequenceNumber + " asked for ahead was canceled");
            }

            if (position == size) {
                if (error != null) {
                    throw error;
                }

                if (isDone) {
                    return C.RESULT_END_OF_INPUT;
                }

                throw new SocketTimeoutException("Segment " + sequenceNumber + " asked for ahead stopped coming");
            }

            int blockOffset = (int) (position % BLOCK_BYTES);
            int count = (int) Math.min(Math.min(readLength, size - position), BLOCK_BYTES - blockOffset);
            System.arraycopy(blocks.getFirst().data, blockOffset, buffer, offset, count);
            position += count;

            if (blockOffset + count == BLOCK_BYTES) {
                allocator.release(blocks.removeFirst());
                allocator.trim();
                notifyAll(); // there's room again
            }

            return count;
        }

        private void awaitBytes() throws InterruptedIOException {
            long endMs = SystemClock.elapsedRealtime() + WAIT_MS;

            try {
                while (size == position && !isDone && !isCanceled) {
                    long leftMs = endMs - SystemClock.elapsedRealtime();

                    if (leftMs <= 0) {
                        return;
                    }

                    wait(leftMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Canceled while waiting for a segment asked for ahead");
            }
        }
    }

    /**
     * Reads the response asked for ahead, else (it failed, or didn't come in time) asks upstream
     */
    @VisibleForTesting
    static final class PrefetchedDataSource implements DataSource {
        private final Fetch fetch;
        private final DataSource upstream;
        private boolean isUpstream;
        @Nullable private Uri uri;

        PrefetchedDataSource(Fetch fetch, DataSource upstream) {
            this.fetch = fetch;
            this.upstream = upstream;
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            upstream.addTransferListener(transferListener);
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            uri = dataSpec.uri;

            // A load retried after an error opens it again (see ContainerMediaChunk#load): it was canceled then
            if (!fetch.awaitStart()) {
                Log.w(TAG, "Segment " + fetch.sequenceNumber + " asked for ahead didn't come: asking again");
                fetch.cancel();
                isUpstream = true;
                return upstream.open(dataSpec);
            }

            return C.LENGTH_UNSET;
        }

        @Override
        public int read(byte[] buffer, int offset, int readLength) throws IOException {
            return isUpstream ? upstream.read(buffer, offset, readLength)
                    : readLength == 0 ? 0 : fetch.read(buffer, offset, readLength);
        }

        @Nullable
        @Override
        public Uri getUri() {
            return isUpstream ? upstream.getUri() : uri;
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return isUpstream ? upstream.getResponseHeaders() : Collections.emptyMap();
        }

        @Override
        public void close() throws IOException {
            if (isUpstream) {
                isUpstream = false;
                upstream.close();
            } else {
                fetch.cancel();
            }
        }
    }
}
