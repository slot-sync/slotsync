package top.bcw2.slotsync.cp.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.ObjectMapper;

import top.bcw2.slotsync.cp.TombstoneRepository;
import top.bcw2.slotsync.cp.session.SessionService;
import top.bcw2.slotsync.cp.token.TokenRepository;
import top.bcw2.slotsync.storage.SlotPage;
import top.bcw2.slotsync.storage.SlotStorage;

class ClientServiceStatsTest {

    private ClientRepository clients;

    private SlotStorage storage;

    private ClientService service;

    @BeforeEach
    void setUp() {
        this.clients = mock(ClientRepository.class);
        this.storage = mock(SlotStorage.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        doAnswer(invocation -> {
            Consumer<TransactionStatus> action = invocation.getArgument(0);
            action.accept(null);
            return null;
        }).when(tx).executeWithoutResult(any());
        this.service = new ClientService(this.clients, mock(TokenRepository.class), mock(TombstoneRepository.class),
                mock(SessionService.class), tx, this.storage, new ObjectMapper());
    }

    /// cid 概览的字节数与用户用量同口径（保留内容字节，含历史版本），
    /// 不是「每个 slot 最新版本大小之和」。
    @Test
    void cidBytesComeFromTheRetainedBytesAggregate() {
        when(this.clients.listCids("user-1")).thenReturn(List.of("c1"));
        when(this.storage.list("user-1", "c1", 0, 0)).thenReturn(new SlotPage(List.of(), 3));
        when(this.storage.totalBytes("user-1", "c1")).thenReturn(500L);

        List<ClientService.ClientStats> stats = this.service.list("user-1", 0, 10);

        assertThat(stats).hasSize(1);
        assertThat(stats.get(0).cid()).isEqualTo("c1");
        assertThat(stats.get(0).slot_count()).isEqualTo(3L);
        assertThat(stats.get(0).total_bytes()).isEqualTo(500L);
    }
}
