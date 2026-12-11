package top.bcw2.slotsync.storage;

import java.util.Arrays;

import com.github.luben.zstd.Zstd;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// issue #17 的编解码约定：版本相对 checkpoint 的 zstd delta 能无损还原，且确实更小。
class VersionDeltaCodecTest {

    @Test
    void deltaAgainstCheckpointRoundTripsAndShrinks() {
        byte[] base = new byte[60_000];
        Arrays.fill(base, (byte) 'A');
        byte[] next = base.clone();
        next[next.length - 1] = 'B';

        byte[] delta = Zstd.compressUsingDict(next, base, 3);

        assertTrue(delta.length < next.length, "delta must be smaller than the full value");
        assertArrayEquals(next, Zstd.decompress(delta, base, next.length),
                "the delta must restore the exact bytes");
    }
}
