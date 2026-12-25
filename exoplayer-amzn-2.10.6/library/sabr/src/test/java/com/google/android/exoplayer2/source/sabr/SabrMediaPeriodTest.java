package com.google.android.exoplayer2.source.sabr;

import static org.junit.Assert.assertEquals;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.Format;
import com.google.android.exoplayer2.SeekParameters;
import com.google.android.exoplayer2.source.DefaultCompositeSequenceableLoaderFactory;
import com.google.android.exoplayer2.source.MediaPeriod;
import com.google.android.exoplayer2.source.MediaSource.MediaPeriodId;
import com.google.android.exoplayer2.source.MediaSourceEventListener.EventDispatcher;
import com.google.android.exoplayer2.source.SampleStream;
import com.google.android.exoplayer2.source.chunk.Chunk;
import com.google.android.exoplayer2.source.chunk.ChunkHolder;
import com.google.android.exoplayer2.source.chunk.MediaChunk;
import com.google.android.exoplayer2.source.sabr.PlayerEmsgHandler.PlayerEmsgCallback;
import com.google.android.exoplayer2.source.sabr.manifest.AdaptationSet;
import com.google.android.exoplayer2.source.sabr.manifest.Period;
import com.google.android.exoplayer2.source.sabr.manifest.Representation;
import com.google.android.exoplayer2.source.sabr.manifest.SabrManifest;
import com.google.android.exoplayer2.source.sabr.manifest.SegmentBase.SegmentTemplate;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.StreamerContext.ClientInfo;
import com.google.android.exoplayer2.trackselection.FixedTrackSelection;
import com.google.android.exoplayer2.trackselection.TrackSelection;
import com.google.android.exoplayer2.upstream.DefaultAllocator;
import com.google.android.exoplayer2.upstream.DefaultLoadErrorHandlingPolicy;
import com.google.android.exoplayer2.upstream.LoaderErrorThrower;
import com.google.android.exoplayer2.util.MimeTypes;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.annotation.Config;

@RunWith(AndroidJUnit4.class)
@Config(sdk = 28)
public class SabrMediaPeriodTest {
    private static final String SABR_URL = "https://rr1---sn-primary.googlevideo.com/videoplayback?source=youtube";
    private final List<FakeChunkSource> sources = new ArrayList<>();
    private int continueLoadingRequests;

    /**
     * The video's source finds that it's opened in the middle of a big segment (see DefaultSabrChunkSource#maybeStartEarlier): the player
     * is told by the period's discontinuity, and the sound starts there too
     */
    @Test
    public void allTracksStartWhereTheVideosSegmentDoes() {
        SabrMediaPeriod period = period();
        assertEquals(9_000_000, period.seekToUs(9_000_000));
        period.continueLoading(9_000_000);
        assertEquals(C.TIME_UNSET, period.readDiscontinuity());
        int requestsBefore = continueLoadingRequests;

        sources.get(0).earlierStartUs = 5_006_000;

        assertEquals(5_006_000, period.readDiscontinuity());
        assertEquals(requestsBefore + 1, continueLoadingRequests); // a source that gave no chunk isn't asked again by itself
        assertEquals(C.TIME_UNSET, period.readDiscontinuity()); // once
        period.continueLoading(5_006_000);
        assertEquals(Arrays.asList(9_000_000L, 5_006_000L), sources.get(0).loadPositionsUs);
        assertEquals(Arrays.asList(9_000_000L, 5_006_000L), sources.get(1).loadPositionsUs);
    }

    private SabrMediaPeriod period() {
        SabrManifest manifest = manifest();
        SabrMediaPeriod period = new SabrMediaPeriod(0, manifest, 0,
                (errorThrower, sabrManifest, periodIndex, adaptationSetIndices, trackSelection, type, offsetMs, enableEventMessageTrack,
                 closedCaptionFormats, playerEmsgHandler, transferListener) -> {
                    FakeChunkSource source = new FakeChunkSource();
                    sources.add(source);
                    return source;
                },
                null, new DefaultLoadErrorHandlingPolicy(),
                new EventDispatcher().withParameters(0, new MediaPeriodId("test"), 0), 0, new LoaderErrorThrower.Dummy(),
                new DefaultAllocator(true, 65_536), new DefaultCompositeSequenceableLoaderFactory(), new PlayerEmsgCallback() {
                    @Override
                    public void onDashManifestRefreshRequested() {
                    }

                    @Override
                    public void onDashManifestPublishTimeExpired(long expiredManifestPublishTimeUs) {
                    }
                });
        period.prepare(new MediaPeriod.Callback() {
            @Override
            public void onPrepared(MediaPeriod mediaPeriod) {
            }

            @Override
            public void onContinueLoadingRequested(MediaPeriod source) {
                continueLoadingRequests++;
            }
        }, 0);
        TrackSelection[] selections = {
                new FixedTrackSelection(period.getTrackGroups().get(0), 0), new FixedTrackSelection(period.getTrackGroups().get(1), 0)};
        period.selectTracks(selections, new boolean[2], new SampleStream[2], new boolean[2], 0);
        assertEquals(2, sources.size());

        return period;
    }

    private static SabrManifest manifest() {
        Format video = Format.createVideoContainerFormat("315", null, MimeTypes.VIDEO_WEBM, MimeTypes.VIDEO_VP9, null, null, 4_000_000,
                3_840, 2_160, 60, null, 0, 0, C.TIME_UNSET);
        Format audio = Format.createAudioContainerFormat("251", null, MimeTypes.AUDIO_WEBM, MimeTypes.AUDIO_OPUS, null, null, 128_000,
                2, 48_000, null, 0, 0, null);
        Period period = new Period("test", 0, Arrays.asList(adaptationSet(0, C.TRACK_TYPE_VIDEO, video),
                adaptationSet(1, C.TRACK_TYPE_AUDIO, audio)));

        return new SabrManifest(C.TIME_UNSET, 60_000, 1_500, false, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET,
                Collections.singletonList(period), SABR_URL, "", null, "test", ClientInfo.getDefaultInstance(), null, -1);
    }

    private static AdaptationSet adaptationSet(int id, int trackType, Format format) {
        return new AdaptationSet(id, trackType, Collections.singletonList(Representation.newInstance(format, SABR_URL,
                new SegmentTemplate(null, 1, 0, 0, C.INDEX_UNSET, 5_000_000L, null, null, null))));
    }

    /**
     * Gives no chunks
     */
    private static final class FakeChunkSource implements SabrChunkSource {
        final List<Long> loadPositionsUs = new ArrayList<>();
        long earlierStartUs = C.TIME_UNSET;

        @Override
        public long takeEarlierStartUs() {
            long startUs = earlierStartUs;
            earlierStartUs = C.TIME_UNSET;
            return startUs;
        }

        @Override
        public void getNextChunk(long playbackPositionUs, long loadPositionUs, List<? extends MediaChunk> queue, ChunkHolder out) {
            loadPositionsUs.add(loadPositionUs);
        }

        @Override
        public void updateManifest(SabrManifest newManifest, int periodIndex) {
        }

        @Override
        public void updateTrackSelection(TrackSelection trackSelection) {
        }

        @Override
        public void release() {
        }

        @Override
        public long getAdjustedSeekPositionUs(long positionUs, SeekParameters seekParameters) {
            return positionUs;
        }

        @Override
        public void maybeThrowError() {
        }

        @Override
        public int getPreferredQueueSize(long playbackPositionUs, List<? extends MediaChunk> queue) {
            return queue.size();
        }

        @Override
        public void onChunkLoadCompleted(Chunk chunk) {
        }

        @Override
        public boolean onChunkLoadError(Chunk chunk, boolean cancelable, Exception e, long blacklistDurationMs) {
            return false;
        }
    }
}
