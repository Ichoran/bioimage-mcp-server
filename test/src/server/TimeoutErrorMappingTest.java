package lab.kerrr.mcpbio.bioimageserver;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.Pipe;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Regression tests for timeout reporting: interrupting a task blocked on an
 * NIO channel read raises {@link ClosedByInterruptException}, which must be
 * reported as {@link ToolResult.ErrorKind#TIMEOUT}, not {@code IO_ERROR}.
 */
class TimeoutErrorMappingTest {

    @Test
    void closedByInterruptExceptionMapsToTimeout() {
        var result = ToolResult.convertError(new ClosedByInterruptException());
        var failure = assertInstanceOf(ToolResult.Failure.class, result);
        assertEquals(ToolResult.ErrorKind.TIMEOUT, failure.kind());
    }

    @Test
    void depositInterruptedDuringPlaneReadReportsTimeout(@TempDir Path dir)
            throws Exception {
        var src = Files.createFile(dir.resolve("src.fake"));
        long total = 4L * 3 * 2; // 4x3 uint8 plane, Z=2, C=1, T=1
        var region = dir.resolve("region.bin");
        try (var raf = new RandomAccessFile(region.toFile(), "rw")) {
            raf.setLength(total);
        }

        BioImageService service = BioImageService.builder()
                .allow(dir.toString())
                .readerFactory(BlockingPlaneReader::new)
                .build();

        var target = new LinkedHashMap<String, Object>();
        target.put("kind", "file");
        target.put("path", region.toString());
        target.put("capacity_bytes", total);

        var args = new LinkedHashMap<String, Object>();
        args.put("path", src.toString());
        args.put("channels", ":");
        args.put("z", ":");
        args.put("t", ":");
        args.put("target", target);
        args.put("timeout_seconds", 1);

        var result = service.deposit(args);
        var failure = assertInstanceOf(ToolResult.Failure.class, result);
        assertEquals(ToolResult.ErrorKind.TIMEOUT, failure.kind(),
                "interrupt-driven channel close must be reported as TIMEOUT: "
                        + failure.message());
    }

    /**
     * Reader whose first plane read blocks on a real interruptible NIO channel
     * read, reproducing Bio-Formats' behaviour when a timeout interrupt lands
     * inside a channel read.
     */
    private static final class BlockingPlaneReader implements ImageReader {
        private final FakeImageReader delegate = FakeImageReader.builder()
                .littleEndian(true)
                .addSeries(FakeImageReader.FakeSeries.simple(
                        4, 3, 2, 1, 1, PixelType.UINT8))
                .build();

        @Override
        public void open(Path path) throws java.io.IOException {
            delegate.open(path);
        }

        @Override
        public int getSeriesCount() {
            return delegate.getSeriesCount();
        }

        @Override
        public ImageMetadata getMetadata(int series,
                ImageMetadata.DetailLevel detailLevel) {
            return delegate.getMetadata(series, detailLevel);
        }

        @Override
        public boolean isLittleEndian(int series) {
            return delegate.isLittleEndian(series);
        }

        @Override
        public byte[] readPlane(int series, int channel, int z, int timepoint)
                throws java.io.IOException {
            var pipe = Pipe.open();
            try {
                // No writer: blocks until the timeout interrupt closes it.
                pipe.source().read(ByteBuffer.allocate(1));
            } finally {
                pipe.source().close();
                pipe.sink().close();
            }
            return delegate.readPlane(series, channel, z, timepoint);
        }

        @Override
        public void close() throws java.io.IOException {
            delegate.close();
        }
    }
}
