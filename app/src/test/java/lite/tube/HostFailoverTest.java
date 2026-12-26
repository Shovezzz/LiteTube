package lite.tube;

import android.net.Uri;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.source.LoadEventInfo;
import androidx.media3.exoplayer.source.MediaLoadData;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.FallbackOptions;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.FallbackSelection;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.services.youtube.ItagItem;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.AudioTrackType;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.SSLHandshakeException;

import static org.junit.Assert.*;

@OptIn(markerClass = UnstableApi.class)
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
public class HostFailoverTest {
    private final FakeHttp http = new FakeHttp();
    private final HostFailover.History history = new HostFailover.History();
    private final HostFailover source = new HostFailover(http, null, history);
    private final byte[] buffer = new byte[8];

    private static DataSpec segment(String node) {
        return new DataSpec.Builder()
                .setUri("https://rr1---" + node + ".googlevideo.com/videoplayback?mn="
                        + node + ",backup-" + node + "&mvi=1&fvip=2")
                .setPosition(100).setLength(8).build();
    }

    @Test public void timeoutAfterPartialReadUsesBackupForRemainingRange() throws Exception {
        DataSpec spec = segment("slow");
        source.open(spec);
        http.available = 3;
        assertEquals(3, read());
        http.readError = new SocketTimeoutException();
        assertThrows(SocketTimeoutException.class, this::read);
        source.close();

        // Media3 повторяет загрузку с позиции экстрактора.
        source.open(spec.subrange(3));
        assertEquals("rr2---backup-slow.googlevideo.com", http.request.uri.getHost());
        assertEquals(spec.uri.getEncodedQuery(), http.request.uri.getEncodedQuery());
        assertEquals(103, http.request.position);
        assertEquals(5, http.request.length);
        http.available = 5;
        assertEquals(5, read());
        assertEquals(C.RESULT_END_OF_INPUT, read());
    }

    @Test public void shortDashResponseResumesWithNewRangeInUrl() throws Exception {
        DataSource dash = Streams.videoFactory(() -> http, () -> null).createDataSource();
        DataSpec spec = segment("short");
        http.contentLength = 3;
        assertEquals(8, dash.open(spec));
        assertEquals("100-107", http.request.uri.getQueryParameter("range"));
        http.available = 3;
        assertEquals(3, dash.read(buffer, 0, 8));
        IOException error = assertThrows(IOException.class, () -> dash.read(buffer, 0, 8));
        assertTrue(error.getCause() instanceof EOFException);
        dash.close();
        http.contentLength = 5;
        dash.open(spec.subrange(3));
        assertEquals("rr2---backup-short.googlevideo.com", http.request.uri.getHost());
        assertEquals("103-107", http.request.uri.getQueryParameter("range"));
        assertEquals(0, http.request.position);
        assertEquals(C.LENGTH_UNSET, http.request.length);
        assertEquals(DataSpec.HTTP_METHOD_POST, http.request.httpMethod);
        dash.close();
    }

    @Test public void parallelSuccessDoesNotUndoFailoverForInterruptedTrack() throws Exception {
        DataSpec spec = segment("parallel");
        FakeHttp other = new FakeHttp();
        HostFailover video = new HostFailover(other, null, history);
        video.open(spec);
        source.open(spec);
        http.readError = new SocketTimeoutException();
        assertThrows(IOException.class, this::read);
        source.close();

        // Эта дорожка пришла с того же узла уже после обрыва первой.
        other.available = 8;
        assertEquals(8, video.read(buffer, 0, 8));
        video.close();

        source.open(spec);
        assertEquals("rr2---backup-parallel.googlevideo.com", http.request.uri.getHost());
    }

    @Test public void unknownLengthAllowsNormalEnd() throws Exception {
        source.open(segment("live").buildUpon().setLength(C.LENGTH_UNSET).build());
        assertEquals(C.RESULT_END_OF_INPUT, read());
    }

    @Test public void truncatedHlsSegmentUsesLengthFromHttp() throws Exception {
        DataSpec spec = new DataSpec.Builder().setUri("https://rr1---hls.googlevideo.com/"
                + "videoplayback/mn/hls,other/mvi/1/fvip/2/segment.ts").build();
        http.contentLength = 12;
        source.open(spec);
        http.available = 8;
        assertEquals(8, read());
        assertThrows(HttpDataSource.HttpDataSourceException.class, this::read);
        source.close();
        source.open(spec.subrange(8));
        assertEquals("rr2---other.googlevideo.com", http.request.uri.getHost());
        assertEquals(8, http.request.position);
    }

    @Test public void hlsManifestNeverGoesToVideoHostsEvenAfterFailure() throws Exception {
        DataSpec playlist = new DataSpec.Builder()
                .setUri("https://manifest.googlevideo.com/api/manifest/hls_playlist/"
                        + "mn/edge,other/mvi/1/fvip/2/playlist.m3u8").build();
        http.status = 503;
        assertThrows(HttpDataSource.InvalidResponseCodeException.class, () -> source.open(playlist));
        assertEquals(1, http.opens);
        source.close();
        http.status = 0;
        source.open(playlist);
        assertEquals(playlist.uri, http.request.uri);
    }

    @Test public void otherDomainsKeepTheirRequestAndRange() throws Exception {
        DataSource dash = Streams.videoFactory(() -> http, () -> null).createDataSource();
        DataSpec spec = segment("external").withUri(
                Uri.parse("https://examplegooglevideo.com/videoplayback?mn=one,two&mvi=1"));
        dash.open(spec);
        assertEquals(spec.uri, http.request.uri);
        assertEquals(DataSpec.HTTP_METHOD_GET, http.request.httpMethod);
        assertEquals(100, http.request.position);
        assertEquals(8, http.request.length);
        dash.close();
    }

    @Test public void cancelledReadDoesNotBlockHost() throws Exception {
        DataSpec spec = segment("seek");
        source.open(spec);
        http.readError = new IOException(new InterruptedIOException());
        assertThrows(IOException.class, this::read);
        source.close();
        source.open(spec);
        assertEquals(spec.uri, http.request.uri);
    }

    @Test public void successfulRedirectPrefersAdvertisedDestination() throws Exception {
        DataSpec spec = segment("redirect");
        http.destination = Uri.parse("https://rr2---backup-redirect.googlevideo.com/video");
        source.open(spec);
        http.available = 8;
        assertEquals(8, read());
        source.close();

        FakeHttp audio = new FakeHttp();
        new HostFailover(audio, null, history).open(spec);
        assertEquals(http.destination.getHost(), audio.request.uri.getHost());
    }

    @Test public void expiredDashLinkIsRenewedWithoutLosingRange() throws Exception {
        DataSpec spec = segment("renew");
        Uri fresh = spec.uri.buildUpon().appendQueryParameter("new", "1").build();
        http.status = 403;
        DataSource dash = Streams.videoFactory(() -> http, () -> {
            http.status = 0;
            return fresh;
        }).createDataSource();
        dash.open(spec.subrange(3));
        assertEquals(2, http.opens);
        assertEquals("1", http.request.uri.getQueryParameter("new"));
        assertEquals("103-107", http.request.uri.getQueryParameter("range"));
        dash.close();
        dash.open(spec.buildUpon().setPosition(108).build());
        assertEquals(3, http.opens);
        assertEquals("1", http.request.uri.getQueryParameter("new"));
        assertEquals("108-115", http.request.uri.getQueryParameter("range"));
        dash.close();
    }

    @Test public void repeatedRejectionDoesNotLoop() {
        http.status = 403;
        DataSource dash = Streams.videoFactory(() -> http, () -> segment("new").uri)
                .createDataSource();
        assertThrows(HttpDataSource.InvalidResponseCodeException.class,
                () -> dash.open(segment("old")));
        assertEquals(2, http.opens);
    }

    @Test public void refreshesOnlyTheUnreachableRemainderOfTheSameDashFile() throws Exception {
        DataSpec spec = segment("partialRenewal");
        Uri fresh = spec.uri.buildUpon().appendQueryParameter("new", "1").build();
        DataSource dash = Streams.videoFactory(() -> http, () -> {
            http.status = 0;
            return fresh;
        }).createDataSource();
        dash.open(spec);
        http.available = 3;
        assertEquals(3, dash.read(buffer, 0, 8));
        assertThrows(HttpDataSource.HttpDataSourceException.class, () -> dash.read(buffer, 0, 8));
        dash.close();
        http.status = 503;
        assertEquals(5, dash.open(spec.subrange(3)));
        assertEquals(fresh.getHost(), http.request.uri.getHost());
        assertEquals("1", http.request.uri.getQueryParameter("new"));
        assertEquals("103-107", http.request.uri.getQueryParameter("range"));
        http.available = 5;
        assertEquals(5, dash.read(buffer, 0, 8));
        dash.close();
    }

    @Test public void rejectedReplacementDoesNotDiscardTheOriginalAfterTemporaryFailure() throws Exception {
        DataSpec spec = segment("keepOriginal");
        int[] requests = {0};
        HostFailover dash = new HostFailover(http, () -> {
            requests[0]++;
            http.status = 403;
            return spec.uri.buildUpon().appendQueryParameter("new", "1").build();
        }, history);
        dash.open(spec);
        http.available = 3;
        assertEquals(3, dash.read(buffer, 0, 8));
        assertThrows(HttpDataSource.HttpDataSourceException.class, () -> dash.read(buffer, 0, 8));
        dash.close();
        http.status = 503;
        assertThrows(HostFailover.AllHostsFailed.class, () -> dash.open(spec.subrange(3)));
        assertEquals("1", http.request.uri.getQueryParameter("new"));
        dash.close();
        http.status = 0;
        assertEquals(5, dash.open(spec.subrange(3)));
        assertEquals(spec.uri.getEncodedQuery(), http.request.uri.getEncodedQuery());
        assertEquals(103, http.request.position);
        assertEquals(1, requests[0]);
        dash.close();
    }

    @Test public void partialRenewalSkipsOfflineNetworkAndDoesNotLoopOrSurviveASeek() throws Exception {
        DataSpec spec = segment("partialOffline");
        int[] requests = {0};
        HostFailover dash = new HostFailover(http, () -> {
            requests[0]++;
            return null;
        }, history);
        dash.open(spec);
        http.available = 3;
        assertEquals(3, dash.read(buffer, 0, 8));
        assertThrows(HttpDataSource.HttpDataSourceException.class, () -> dash.read(buffer, 0, 8));
        dash.close();
        http.openError = new UnknownHostException();
        assertThrows(HostFailover.AllHostsFailed.class, () -> dash.open(spec.subrange(3)));
        assertEquals(0, requests[0]);
        dash.close();
        http.openError = null;
        http.status = 503;
        for (int i = 0; i < 2; i++) {
            assertThrows(HostFailover.AllHostsFailed.class, () -> dash.open(spec.subrange(3)));
            dash.close();
        }
        assertEquals(1, requests[0]);
        http.status = 0;
        dash.open(spec);
        http.available = 3;
        dash.read(buffer, 0, 8);
        assertThrows(HttpDataSource.HttpDataSourceException.class, () -> dash.read(buffer, 0, 8));
        dash.close();
        http.status = 503;
        assertThrows(HostFailover.AllHostsFailed.class,
                () -> dash.open(spec.buildUpon().setPosition(200).build()));
        assertEquals(1, requests[0]);
    }

    @Test public void onlyRejectedStreamLinksAreRenewed() throws Exception {
        DataSpec spec = segment("renewalCodes");
        for (int status : new int[]{403, 404, 410}) {
            http.status = status;
            DataSource dash = new HostFailover(http, () -> {
                http.status = 0;
                return spec.uri.buildUpon().appendQueryParameter("new", "1").build();
            }, history);
            dash.open(spec);
            assertEquals("1", http.request.uri.getQueryParameter("new"));
            dash.close();
        }
        http.status = 429;
        HostFailover dash = new HostFailover(http, () -> {
            fail("Не нужно запрашивать новую ссылку при ограничении частоты запросов");
            return null;
        }, history);
        assertThrows(HttpDataSource.InvalidResponseCodeException.class, () -> dash.open(spec));
        assertEquals(7, http.opens);
    }

    @Test public void retriesMetadataOnceForBriefNetworkErrorsOnly() {
        SSLHandshakeException closed = new SSLHandshakeException("connection closed");
        closed.initCause(new EOFException());
        assertTrue(Streams.retryInfo(closed, 8_000));
        assertTrue(Streams.retryInfo(new UnknownHostException(), 100));
        assertTrue(Streams.retryInfo(new IOException(new SocketException()), 1000));
        assertTrue(Streams.retryInfo(new SocketTimeoutException(), 2000));
        assertFalse(Streams.retryInfo(new InterruptedIOException(), 100));
        assertFalse(Streams.retryInfo(new SSLHandshakeException("certificate error"), 100));
        assertFalse(Streams.retryInfo(new IllegalStateException(), 150));
        assertFalse(Streams.retryInfo(closed, 15_000));
    }

    @Test public void alternativeKeepsResolutionAndUsesOnlySupportedTracks() throws Exception {
        Streams.Choice choice = new Streams.Choice();
        choice.video = video(137, "avc1", 1080);
        choice.audio = new AudioStream.Builder().setId("140")
                .setContent("https://example.org/audio", true)
                .setMediaFormat(MediaFormat.M4A).setAverageBitrate(128).build();
        choice.videos.add(choice.video);
        choice.videos.add(video(247, "vp09", 720));
        assertNull(Streams.alternative(choice, false));
        VideoStream vp9 = video(248, "vp09", 1080);
        choice.videos.add(vp9);
        assertSame(vp9, Streams.alternative(choice, false));
        assertSame(vp9, Streams.alternative(choice, true));
        choice.video = vp9;
        assertEquals(137, Streams.alternative(choice, false).getItag());
        choice.audio = null;
        assertNull(Streams.alternative(choice, false));
    }

    private static VideoStream video(int id, String codec, int height) throws Exception {
        ItagItem itag = ItagItem.getItag(id);
        itag.setCodec(codec);
        itag.setHeight(height);
        return new VideoStream.Builder().setId(String.valueOf(id)).setIsVideoOnly(true)
                .setContent("https://example.org/video", true).setItagItem(itag)
                .setMediaFormat(codec.startsWith("avc") ? MediaFormat.MPEG_4 : MediaFormat.WEBM)
                .setResolution(height + "p").build();
    }

    private static void setRate(VideoStream v, int kbps) {
        v.getItagItem().setContentLength(kbps * 125_000L);
        v.getItagItem().setApproxDurationMs(1_000_000);
    }

    @Test public void heavyFallbackDoesNotDoubleTrafficOnPoorConnection() throws Exception {
        Streams.Choice c = new Streams.Choice();
        c.audio = audio(251, 160, null, null, null, 2);
        c.video = video(299, "avc1", 1080);
        VideoStream expensive = video(303, "vp09", 1080);
        VideoStream cheaper = video(298, "avc1", 720);
        VideoStream small = video(135, "avc1", 480);
        setRate(c.video, 7700);
        setRate(expensive, 16300);
        setRate(cheaper, 4200);
        setRate(small, 1000);
        c.videos.addAll(Arrays.asList(c.video, expensive, small, cheaper));
        assertSame(cheaper, Streams.alternative(c, false));
        assertSame(cheaper, Streams.alternative(c, true));
        assertEquals(299, c.video.getItag());
        setRate(expensive, 5500);
        assertSame(expensive, Streams.alternative(c, false));
        // Если обе дорожки помещаются в буфер, сохраняем разрешение.
        setRate(c.video, 1400);
        setRate(expensive, 1900);
        assertSame(expensive, Streams.alternative(c, false));
    }

    private static AudioStream audio(int id, int bitrate, String track, AudioTrackType type,
                                     Locale locale, int channels) throws Exception {
        ItagItem itag = ItagItem.getItag(id);
        itag.setCodec(id == 140 ? "mp4a.40.2" : "opus");
        itag.setAudioChannels(channels);
        itag.setAudioTrackId(track);
        return new AudioStream.Builder().setId(String.valueOf(id)).setItagItem(itag)
                .setContent("https://example.org/audio", true).setAverageBitrate(bitrate)
                .setMediaFormat(itag.getMediaFormat()).setAudioTrackId(track)
                .setAudioTrackType(type).setAudioLocale(locale).build();
    }

    @Test public void opusKeepsTheSameSoundtrack() throws Exception {
        AudioTrackType original = AudioTrackType.ORIGINAL;
        AudioStream aac = audio(140, 128, "en.1", original, Locale.ENGLISH, 2);
        AudioStream opus = audio(251, 160, "en.1", original, Locale.ENGLISH, 2);
        assertNull(Streams.matchingOpus(aac, Arrays.asList(aac,
                audio(251, 160, "en.2", original, Locale.ENGLISH, 2),
                audio(251, 160, "en.1", original, Locale.FRENCH, 2),
                audio(251, 160, "en.1", AudioTrackType.DUBBED, Locale.ENGLISH, 2),
                audio(251, 160, "en.1", AudioTrackType.DESCRIPTIVE, Locale.ENGLISH, 2),
                audio(251, 160, "en.1", original, Locale.ENGLISH, 1),
                audio(250, 70, "en.1", original, Locale.ENGLISH, 2))));
        assertSame(opus, Streams.matchingOpus(aac, Arrays.asList(aac, opus)));
        assertNull(Streams.matchingOpus(opus, Arrays.asList(aac, opus)));
    }

    @Test public void opusCanMatchSingleUnlabelledTrack() throws Exception {
        AudioStream aac = audio(140, 128, null, null, null, 2);
        AudioStream opus = audio(251, 160, null, null, null, 2);
        assertSame(opus, Streams.matchingOpus(aac, Arrays.asList(
                audio(250, 70, null, null, null, 2), opus, aac)));
    }

    @Test public void refreshingRequiresUnchangedDashFileAndIndex() throws Exception {
        VideoStream old = video(137, "avc1", 1080);
        VideoStream fresh = video(137, "avc1", 1080);
        assertFalse(Streams.sameDashFile(old, fresh));
        old.getItagItem().setContentLength(123456);
        fresh.getItagItem().setContentLength(123456);
        assertTrue(Streams.sameDashFile(old, fresh));
        fresh.getItagItem().setContentLength(123457);
        assertFalse(Streams.sameDashFile(old, fresh));
        fresh.getItagItem().setContentLength(123456);
        fresh.getItagItem().setLastModified(2000);
        assertFalse(Streams.sameDashFile(old, fresh));
        old.getItagItem().setLastModified(2000);
        assertTrue(Streams.sameDashFile(old, fresh));
        fresh.getItagItem().setIndexEnd(1024);
        assertFalse(Streams.sameDashFile(old, fresh));
    }

    @Test public void refreshingCannotReplaceAudioWithAnotherLanguage() throws Exception {
        AudioStream old = audio(251, 160, null, null, Locale.ENGLISH, 2);
        AudioStream other = audio(251, 160, null, null, Locale.FRENCH, 2);
        old.getItagItem().setContentLength(123456);
        other.getItagItem().setContentLength(123456);
        assertTrue(Streams.sameDashFile(old, old));
        assertFalse(Streams.sameDashFile(old, other));
    }

    @Test public void audioFailureDoesNotIdentifyVideoAsUnavailable() {
        DataSpec base = segment("audioOnly");
        DataSpec audio = base.withUri(base.uri.buildUpon().appendQueryParameter("itag", "140").build());
        http.status = 503;
        HostFailover.AllHostsFailed down = assertThrows(HostFailover.AllHostsFailed.class,
                () -> source.open(audio));
        assertTrue(down.isTrack(140));
        assertFalse(down.isTrack(137));
    }

    @Test public void parallelFailureDoesNotExcludeOnlyWorkingBackup() {
        List<String> hosts = Arrays.asList("primary", "backup", "redirector.googlevideo.com");
        history.failed("primary", 100, 600_000);
        history.success("backup", 200);
        history.failed("backup", 250, 600_000);
        history.failed("redirector.googlevideo.com", 300, 600_000);
        assertEquals(Collections.singletonList("backup"), history.order(hosts, 400));
        assertTrue(history.recentSuccess(hosts, 400));
        // Если и повтор отказал, не застреваем на том же сервере до истечения таймера.
        history.failed("backup", 500, 600_000);
        assertEquals(Collections.singletonList("primary"), history.order(hosts, 600));
        assertFalse(history.recentSuccess(hosts, 100_000));
        assertEquals(Collections.singletonList("primary"), history.order(hosts, 100_000));
        history.failed("primary", 100_001, 600_000);
        assertEquals(Collections.singletonList("backup"), history.order(hosts, 100_002));
    }

    @Test public void onlyCompletedMediaOnThisTrackExtendsRetries() throws Exception {
        DataSpec spec = segment("resume");
        HostFailover dash = new HostFailover(http, () -> null, history);
        http.available = 8;
        dash.open(spec.buildUpon().setPosition(0).build());
        assertEquals(8, dash.read(buffer, 0, 8));
        dash.close();
        http.status = 503;
        HostFailover.AllHostsFailed afterHeader = assertThrows(HostFailover.AllHostsFailed.class,
                () -> dash.open(spec));
        assertTrue(afterHeader.recentlyWorked);
        assertFalse(afterHeader.hadMedia);
        dash.close();

        http.status = 0;
        http.available = 8;
        dash.open(spec);
        assertEquals(8, dash.read(buffer, 0, 8));
        dash.close();
        http.status = 503;
        assertTrue(assertThrows(HostFailover.AllHostsFailed.class, () -> dash.open(spec)).hadMedia);
        dash.close();
        HostFailover other = new HostFailover(http, () -> null, history);
        assertFalse(assertThrows(HostFailover.AllHostsFailed.class, () -> other.open(spec)).hadMedia);
    }

    @Test public void longInterruptionDuringPlaybackAllowsMoreRetriesThanStartup() throws Exception {
        DataSpec spec = segment("vod");
        HttpDataSource.HttpDataSourceException cause =
                HttpDataSource.HttpDataSourceException.createForIOException(
                        new SocketTimeoutException(), spec, HttpDataSource.HttpDataSourceException.TYPE_OPEN);
        HostFailover.AllHostsFailed down = new HostFailover.AllHostsFailed(cause, true, true);
        MediaLoadData media = new MediaLoadData(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_VIDEO,
                null, C.SELECTION_REASON_UNKNOWN, null, 30_000, 35_000);
        assertEquals(3000, Streams.RETRY.getRetryDelayMsFor(new LoadErrorInfo(
                new LoadEventInfo.Builder(1, spec, 0).setLoadDurationMs(12_000).build(),
                media, down, 6)));
        LoadEventInfo event = new LoadEventInfo.Builder(1, spec, 0).setLoadDurationMs(20_000).build();
        assertEquals(3000, Streams.RETRY.getRetryDelayMsFor(new LoadErrorInfo(event, media, down, 9)));
        HostFailover.AllHostsFailed startup = new HostFailover.AllHostsFailed(cause, true, false);
        assertEquals(C.TIME_UNSET, Streams.RETRY.getRetryDelayMsFor(
                new LoadErrorInfo(event, media, startup, 2)));
    }

    @Test public void dashKeepsRetryWindowForContinuationButNotAfterSeek() throws Exception {
        DataSpec spec = segment("continuation");
        HostFailover dash = new HostFailover(http, () -> null, history);
        http.available = 8;
        dash.open(spec);
        assertEquals(8, dash.read(buffer, 0, 8));
        dash.close();
        DataSpec next = spec.buildUpon().setPosition(108).build();
        http.available = 3;
        dash.open(next);
        assertEquals(3, dash.read(buffer, 0, 8));
        assertThrows(HttpDataSource.HttpDataSourceException.class, () -> dash.read(buffer, 0, 8));
        dash.close();
        http.status = 503;
        assertTrue(assertThrows(HostFailover.AllHostsFailed.class,
                () -> dash.open(next.subrange(3))).hadMedia);
        dash.close();
        DataSpec seek = next.buildUpon().setPosition(12345).build();
        assertFalse(assertThrows(HostFailover.AllHostsFailed.class, () -> dash.open(seek)).hadMedia);
    }

    @Test public void lostConnectionAfterBufferDrainsHasBoundedRetries() {
        DataSpec spec = segment("offline");
        HttpDataSource.HttpDataSourceException cause =
                HttpDataSource.HttpDataSourceException.createForIOException(
                        new SocketException("Network unreachable"), spec,
                        HttpDataSource.HttpDataSourceException.TYPE_OPEN);
        HostFailover.AllHostsFailed down = new HostFailover.AllHostsFailed(cause, true, true);
        MediaLoadData media = new MediaLoadData(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_VIDEO,
                null, C.SELECTION_REASON_UNKNOWN, null, 30_000, 35_000);
        int limit = Streams.RETRY.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA);
        assertTrue(limit > 12);
        assertEquals(4, Streams.RETRY.getMinimumLoadableRetryCount(C.DATA_TYPE_MANIFEST));
        LoadEventInfo event = new LoadEventInfo.Builder(1, spec, 0).setLoadDurationMs(30_000).build();
        assertEquals(3000, Streams.RETRY.getRetryDelayMsFor(new LoadErrorInfo(event, media, down, 12)));
        assertEquals(C.TIME_UNSET, Streams.RETRY.getRetryDelayMsFor(
                new LoadErrorInfo(event, media, down, limit + 1)));
        assertEquals(C.TIME_UNSET, Streams.RETRY.getRetryDelayMsFor(new LoadErrorInfo(
                new LoadEventInfo.Builder(1, spec, 0).setLoadDurationMs(45_000).build(),
                media, down, 14)));
        assertEquals(C.TIME_UNSET, Streams.RETRY.getRetryDelayMsFor(
                new LoadErrorInfo(event, media, new IOException(), 5)));
    }

    @Test public void repeatedPartialReadsShareThePlaybackBudget() {
        DataSpec spec = segment("partial");
        MediaLoadData media = new MediaLoadData(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_VIDEO,
                null, C.SELECTION_REASON_UNKNOWN, null, 30_000, 35_000);
        LoadEventInfo.Builder event = new LoadEventInfo.Builder(1, spec, 0).setLoadDurationMs(18_000);
        IOException timeout = HttpDataSource.HttpDataSourceException.createForIOException(
                new SocketTimeoutException(), spec, HttpDataSource.HttpDataSourceException.TYPE_READ);
        IOException cancel = HttpDataSource.HttpDataSourceException.createForIOException(
                new InterruptedIOException(), spec, HttpDataSource.HttpDataSourceException.TYPE_READ);
        assertEquals(C.TIME_UNSET, Streams.RETRY.getRetryDelayMsFor(
                new LoadErrorInfo(event.build(), media, timeout, 5)));
        event.setBytesLoaded(3);
        assertEquals(3000, Streams.RETRY.getRetryDelayMsFor(
                new LoadErrorInfo(event.build(), media, timeout, 5)));
        assertEquals(C.TIME_UNSET, Streams.RETRY.getRetryDelayMsFor(
                new LoadErrorInfo(event.build(), media, cancel, 5)));
        assertEquals(C.TIME_UNSET, Streams.RETRY.getRetryDelayMsFor(new LoadErrorInfo(
                event.setLoadDurationMs(45_000).build(), media, timeout, 9)));
    }

    @Test public void stalledHlsVideoAllowsOneFallbackAndWaitsLongerAfterPartialRead() {
        DataSpec spec = segment("hlsFallback");
        HostFailover.AllHostsFailed down = new HostFailover.AllHostsFailed(
                HttpDataSource.HttpDataSourceException.createForIOException(
                        new SocketTimeoutException(), spec, HttpDataSource.HttpDataSourceException.TYPE_OPEN),
                true, true);
        FallbackOptions options = new FallbackOptions(1, 0, 3, 0, false);
        MediaLoadData video = new MediaLoadData(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_DEFAULT,
                null, C.SELECTION_REASON_UNKNOWN, null, 30_000, 35_000);
        MediaLoadData audio = new MediaLoadData(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_AUDIO,
                null, C.SELECTION_REASON_UNKNOWN, null, 30_000, 35_000);
        LoadEventInfo.Builder event = new LoadEventInfo.Builder(1, spec, 0).setLoadDurationMs(7400);
        LoadErrorInfo failure = new LoadErrorInfo(event.build(), video, down, 2);
        FallbackSelection next = Streams.RETRY.getFallbackSelectionFor(options, failure);
        assertNotNull(next);
        assertEquals(LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK, next.type);
        assertEquals(60_000, next.exclusionDurationMs);
        assertNull(Streams.RETRY.getFallbackSelectionFor(new FallbackOptions(1, 0, 1, 0, false), failure));
        assertNull(Streams.RETRY.getFallbackSelectionFor(new FallbackOptions(1, 0, 3, 1, false), failure));
        assertNull(Streams.RETRY.getFallbackSelectionFor(options,
                new LoadErrorInfo(event.build(), audio, down, 2)));
        assertNull(Streams.RETRY.getFallbackSelectionFor(options,
                new LoadErrorInfo(event.setBytesLoaded(1024).build(), video, down, 2)));
        event.setLoadDurationMs(12_000);
        IOException timeout = HttpDataSource.HttpDataSourceException.createForIOException(
                new SocketTimeoutException(), spec, HttpDataSource.HttpDataSourceException.TYPE_READ);
        assertNull(Streams.RETRY.getFallbackSelectionFor(options,
                new LoadErrorInfo(event.build(), video, timeout, 1)));
        assertNotNull(Streams.RETRY.getFallbackSelectionFor(options,
                new LoadErrorInfo(event.build(), video, timeout, 2)));
        assertNotNull(Streams.RETRY.getFallbackSelectionFor(options,
                new LoadErrorInfo(event.build(), video, down, 3)));
        assertNull(Streams.RETRY.getFallbackSelectionFor(options,
                new LoadErrorInfo(event.build(), audio, timeout, 3)));
    }

    @Test public void unavailableServersAreReportedOnlyForFailedRequest() throws Exception {
        http.status = 503;
        IOException down = assertThrows(HostFailover.AllHostsFailed.class,
                () -> source.open(segment("down")));
        assertEquals(3, http.opens);
        assertEquals(800, retryDelay(down, 1, 0));
        assertEquals(3200, retryDelay(down, 4, 4800));
        assertEquals(C.TIME_UNSET, retryDelay(down, 5, 7900));
        assertEquals(C.TIME_UNSET, retryDelay(down, 1, 10000));
        IOException timeout = HttpDataSource.HttpDataSourceException.createForIOException(
                new SocketTimeoutException(), segment("audio"),
                HttpDataSource.HttpDataSourceException.TYPE_READ);
        assertEquals(800, retryDelay(timeout, 2, 10000));
        source.close();
        http.status = 403;
        IOException expired = assertThrows(HttpDataSource.InvalidResponseCodeException.class,
                () -> source.open(segment("expired")));
        assertEquals(4, http.opens);
        assertEquals(C.TIME_UNSET, retryDelay(expired, 1, 0));
    }

    private long retryDelay(IOException error, int count, long elapsedMs) {
        return Streams.RETRY.getRetryDelayMsFor(new LoadErrorInfo(
                new LoadEventInfo.Builder(1, http.request, 0).setLoadDurationMs(elapsedMs).build(),
                new MediaLoadData(C.DATA_TYPE_MEDIA), error, count));
    }

    private int read() throws IOException {
        return source.read(buffer, 0, buffer.length);
    }

    private static final class FakeHttp implements DataSource {
        DataSpec request;
        Uri destination;
        int opens, status, available;
        long contentLength = C.LENGTH_UNSET;
        IOException openError, readError;

        @Override public long open(DataSpec spec) throws IOException {
            request = spec;
            opens++;
            if (openError != null) {
                throw HttpDataSource.HttpDataSourceException.createForIOException(
                        openError, spec, HttpDataSource.HttpDataSourceException.TYPE_OPEN);
            }
            if (status != 0) {
                throw new HttpDataSource.InvalidResponseCodeException(status, null, null,
                        Collections.emptyMap(), spec, new byte[0]);
            }
            return contentLength;
        }

        @Override public int read(byte[] b, int offset, int length) throws IOException {
            if (readError != null) throw readError;
            if (available == 0) return C.RESULT_END_OF_INPUT;
            int n = Math.min(available, length);
            available -= n;
            return n;
        }

        @Override public void close() { readError = null; }
        @Override public Uri getUri() { return destination == null ? request.uri : destination; }
        @Override public void addTransferListener(TransferListener listener) {}
    }
}
