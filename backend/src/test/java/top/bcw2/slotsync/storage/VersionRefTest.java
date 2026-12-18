package top.bcw2.slotsync.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class VersionRefTest {

    @Test
    void tokenRoundTrips() {
        VersionRef ref = new VersionRef(7, 1);
        assertThat(ref.token()).isEqualTo("7:1");
        assertThat(VersionRef.parse(ref.token())).isEqualTo(ref);
    }

    @Test
    void parsesStrongEtags() {
        assertThat(VersionRef.parse("\"7:1\"")).isEqualTo(new VersionRef(7, 1));
        assertThat(VersionRef.parse(" 7:1 ")).isEqualTo(new VersionRef(7, 1));
    }

    @Test
    void rejectsWeakEtags() {
        // issue #68：弱验证器不支持，一律按非法处理（不再剥离 `W/`）。
        assertThatThrownBy(() -> VersionRef.parse("W/\"7:1\"")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ordersByIncarnationThenVersion() {
        assertThat(new VersionRef(1, 9)).isLessThan(new VersionRef(2, 1));
        assertThat(new VersionRef(2, 1)).isLessThan(new VersionRef(2, 2));
        assertThat(new VersionRef(2, 1)).isEqualByComparingTo(new VersionRef(2, 1));
    }

    @Test
    void rejectsMalformedTokens() {
        assertThatThrownBy(() -> VersionRef.parse("nope")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> VersionRef.parse("1:")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> VersionRef.parse(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
