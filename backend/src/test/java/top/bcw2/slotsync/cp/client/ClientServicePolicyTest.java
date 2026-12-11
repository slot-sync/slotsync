package top.bcw2.slotsync.cp.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.ObjectMapper;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.TombstoneRepository;
import top.bcw2.slotsync.cp.session.SessionService;
import top.bcw2.slotsync.cp.token.TokenRepository;
import top.bcw2.slotsync.storage.SlotStorage;

class ClientServicePolicyTest {

    private static final String SPEC_POLICY = """
            {"v":1,"retention":{"window":"1w","min_age":14400000000,"top":5,"rank":"age",\
            "expire_checkpoint":false,"rescan_reclaimed":false}}""";

    private ClientRepository clients;

    private ClientService service;

    @BeforeEach
    void setUp() {
        this.clients = mock(ClientRepository.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        doAnswer(invocation -> {
            Consumer<TransactionStatus> action = invocation.getArgument(0);
            action.accept(null);
            return null;
        }).when(tx).executeWithoutResult(any());
        this.service = new ClientService(this.clients, mock(TokenRepository.class), mock(TombstoneRepository.class),
                mock(SessionService.class), tx, mock(SlotStorage.class), new ObjectMapper());
    }

    private String captureInsertedPolicy() {
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(this.clients).insert(eq("user-1"), eq("cid-1"), captor.capture());
        return captor.getValue();
    }

    @Test
    void storesThePolicyInSpecShape() {
        this.service.create("user-1", "cid-1", SPEC_POLICY);
        String stored = captureInsertedPolicy();
        assertThat(stored)
                .contains("\"min_age\":14400000000")
                .contains("\"window\":\"1w\"")
                .contains("\"rank\":\"age\"")
                .contains("\"expire_checkpoint\":false")
                .doesNotContain("minAgeMicros")
                .doesNotContain("expireCheckpoint");
    }

    /// 读端点按原样返回 → 用户改完策略再 PUT 回去必须仍然合法（回环可 PUT）。
    @Test
    void storedPolicyCanBePutBack() {
        this.service.create("user-1", "cid-1", SPEC_POLICY);
        String stored = captureInsertedPolicy();
        when(this.clients.updatePolicy(any(), any(), any())).thenReturn(true);

        this.service.updatePolicy("user-1", "cid-1", stored);

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(this.clients).updatePolicy(eq("user-1"), eq("cid-1"), captor.capture());
        assertThat(captor.getValue()).isEqualTo(stored);
    }

    @Test
    void rejectsInvalidPolicy() {
        assertThatThrownBy(() -> this.service.create("user-1", "cid-1",
                "{\"v\":1,\"retention\":{\"window\":\"1w\",\"min_age\":1,\"top\":1}}"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("invalid_request"));
        verifyNoInteractions(this.clients);
    }

    @Test
    void rejectsWrongPolicyVersion() {
        assertThatThrownBy(() -> this.service.create("user-1", "cid-1",
                "{\"v\":2,\"retention\":{\"window\":\"1w\",\"min_age\":1,\"top\":1,\"rank\":\"age\","
                        + "\"expire_checkpoint\":false,\"rescan_reclaimed\":false}}"))
                .isInstanceOf(ApiException.class);
        verifyNoInteractions(this.clients);
    }
}
