package top.bcw2.slotsync.cp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import top.bcw2.slotsync.common.Page;

class PaginationTest {

    @Test
    void returnsNullWhenNoRangeGiven() {
        assertThat(Pagination.parse(null, null, null)).isNull();
    }

    @Test
    void parsesRangeParameter() {
        Page page = Pagination.parse("10:20", null, null);
        assertThat(page.start()).isEqualTo(10);
        assertThat(page.end()).isEqualTo(20);
    }

    @Test
    void parsesSeparateStartAndEnd() {
        Page page = Pagination.parse(null, 5, 9);
        assertThat(page.start()).isEqualTo(5);
        assertThat(page.end()).isEqualTo(9);
    }

    @Test
    void defaultsMissingStartToZero() {
        Page page = Pagination.parse(null, null, 9);
        assertThat(page.start()).isZero();
        assertThat(page.end()).isEqualTo(9);
    }

    @Test
    void rejectsRangeWithoutColon() {
        assertThatThrownBy(() -> Pagination.parse("abc", null, null))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).status().value()).isEqualTo(400))
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("invalid_request"));
    }

    @Test
    void rejectsNonNumericRange() {
        assertThatThrownBy(() -> Pagination.parse("a:b", null, null))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void rejectsReversedRange() {
        assertThatThrownBy(() -> Pagination.parse("20:10", null, null))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void rejectsNegativeStart() {
        assertThatThrownBy(() -> Pagination.parse(null, -1, 10))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("invalid_request"));
    }
}
