package com.ssafy.lancit.domain.contract;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.ssafy.lancit.domain.contract.dto.ContractDTO;
import com.ssafy.lancit.domain.contract.mapper.ContractMapper;
import com.ssafy.lancit.domain.contract.scheduler.ContractScheduler;
import com.ssafy.lancit.domain.notification.service.NotificationService;
import com.ssafy.lancit.global.enums.ContractStatus;
import com.ssafy.lancit.global.enums.NotificationType;

@ExtendWith(MockitoExtension.class)
class ContractSchedulerTest {

    @InjectMocks private ContractScheduler scheduler;
    @Mock private ContractMapper contractMapper;
    @Mock private NotificationService notificationService;

    @Test
    @DisplayName("대상 100건이어도 계약을 다시 조회하지 않는다 — 대상 조회 1번에 당사자 이메일까지")
    void targets_loadedOnce_noPerContractLookup() {
        List<ContractDTO> targets = IntStream.rangeClosed(1, 100).mapToObj(ContractSchedulerTest::contract).toList();
        given(contractMapper.findCompletedPendingTargets()).willReturn(targets);
        given(contractMapper.transitionStatus(anyInt(), eq(ContractStatus.IN_PROGRESS), eq(ContractStatus.COMPLETED_PENDING)))
                .willReturn(1);

        scheduler.updateCompletedPendingContracts();

        verify(contractMapper, times(1)).findCompletedPendingTargets();
        verify(contractMapper, never()).findById(anyInt());
        verify(notificationService).createNotification("c7@test.com", NotificationType.CONTRACT_COMPLETED_PENDING, 7);
        verify(notificationService).createNotification("f7@test.com", NotificationType.CONTRACT_COMPLETED_PENDING, 7);
    }

    @Test
    @DisplayName("그 사이 상태가 바뀐 계약은 알림 없이 건너뛴다")
    void alreadyChanged_skipped() {
        given(contractMapper.findCompletedPendingTargets()).willReturn(List.of(contract(1)));
        given(contractMapper.transitionStatus(1, ContractStatus.IN_PROGRESS, ContractStatus.COMPLETED_PENDING)).willReturn(0);

        scheduler.updateCompletedPendingContracts();

        verify(notificationService, never()).createNotification(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), anyInt());
    }

    private static ContractDTO contract(int id) {
        return ContractDTO.builder().contractId(id).companyEmail("c" + id + "@test.com").freelancerEmail("f" + id + "@test.com").build();
    }
}
