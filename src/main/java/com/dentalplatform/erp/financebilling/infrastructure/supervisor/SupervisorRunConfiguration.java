package com.dentalplatform.erp.financebilling.infrastructure.supervisor;

import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class SupervisorRunConfiguration {
    @Bean
    BusinessSupervisorUseCase supervisorDecision(DebtReadPort debt, IncomeReadPort income, StockReadPort stock) {
        return new BusinessSupervisorUseCase(debt, income, stock);
    }
}
