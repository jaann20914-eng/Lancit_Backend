package com.ssafy.lancit.domain.contract.scheduler;

import java.util.List;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.ssafy.lancit.domain.contract.dto.ContractDTO;
import com.ssafy.lancit.domain.contract.mapper.ContractMapper;
import com.ssafy.lancit.domain.notification.service.NotificationService;
import com.ssafy.lancit.global.enums.ContractStatus;
import com.ssafy.lancit.global.enums.NotificationType;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class ContractScheduler {

    private final ContractMapper contractMapper;
    private final NotificationService notificationService;

    @Scheduled(cron = "0 0 0 * * *")
    @Transactional
    public void updateCompletedPendingContracts() {

        // 대상과 당사자 이메일을 쿼리 1번으로 읽는다. 예전에는 대상 id만 읽고 계약마다 findById를 다시 불렀다.
        List<ContractDTO> targets =
                contractMapper.findCompletedPendingTargets();

        for (ContractDTO contract : targets) {
            Integer contractId = contract.getContractId();

            // 그 사이 파기된 계약은 건너뛴다 (IN_PROGRESS일 때만 바뀐다)
            int changed = contractMapper.transitionStatus(
                    contractId,
                    ContractStatus.IN_PROGRESS,
                    ContractStatus.COMPLETED_PENDING
            );
            if (changed != 1) {
                continue;
            }

            notificationService.createNotification(
                    contract.getCompanyEmail(),
                    NotificationType.CONTRACT_COMPLETED_PENDING,
                    contractId
            );

            notificationService.createNotification(
                    contract.getFreelancerEmail(),
                    NotificationType.CONTRACT_COMPLETED_PENDING,
                    contractId
            );
        }
    }
}