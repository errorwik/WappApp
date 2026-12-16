package com.example.wapp.data.repository

import com.example.wapp.CustomUssd
import com.example.wapp.Step
import com.example.wapp.UssdStepsParser
import com.example.wapp.data.local.SyncState
import com.example.wapp.data.local.dao.WorkflowDao
import com.example.wapp.data.local.entity.WorkflowEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

class WorkflowRepository(
    private val workflowDao: WorkflowDao
) {
    fun observeCustomWorkflows(): Flow<List<CustomUssd>> {
        return workflowDao.observeCustomWorkflows().map { list ->
            list.map { it.toCustomUssd() }
        }
    }

    fun observeDefaultWorkflows(): Flow<List<WorkflowEntity>> {
        return workflowDao.observeDefaultWorkflows()
    }

    suspend fun getCustomWorkflowsOnce(): List<CustomUssd> {
        return workflowDao.getCustomWorkflowsOnce().map { it.toCustomUssd() }
    }

    suspend fun getDefaultWorkflowsOnce(): List<WorkflowEntity> {
        val all = workflowDao.getDefaultWorkflowByType("Cash In")
        return listOfNotNull(
            all,
            workflowDao.getDefaultWorkflowByType("Cash Out"),
            workflowDao.getDefaultWorkflowByType("Airtime"),
            workflowDao.getDefaultWorkflowByType("Pay Merchant")
        )
    }

    suspend fun saveCustomWorkflow(
        id: String? = null,
        name: String,
        ussdCode: String,
        stepsString: String,
        sim: Int,
        isStepByStep: Boolean
    ): WorkflowEntity {
        val now = System.currentTimeMillis()
        val existing = id?.let { workflowDao.getWorkflowById(it) }
        val entity = if (existing != null) {
            existing.copy(
                name = if (existing.isSystemDefault) existing.name else name.trim(),
                ussdCode = ussdCode.trim(),
                stepsString = stepsString.trim(),
                simSlot = sim.coerceIn(0, 1),
                isStepByStep = isStepByStep,
                version = existing.version + 1L,
                syncState = SyncState.WAITING,
                updatedAt = now
            )
        } else {
            WorkflowEntity(
                id = id ?: UUID.randomUUID().toString(),
                name = name.trim(),
                ussdCode = ussdCode.trim(),
                stepsString = stepsString.trim(),
                simSlot = sim.coerceIn(0, 1),
                isStepByStep = isStepByStep,
                isSystemDefault = false,
                transactionType = "CUSTOM",
                version = 1L,
                syncState = SyncState.LOCAL_ONLY,
                createdAt = now,
                updatedAt = now
            )
        }
        workflowDao.upsertWorkflow(entity)
        return entity
    }

    suspend fun resetSystemDefaultWorkflow(id: String): WorkflowEntity? {
        val factory = defaultSystemWorkflows().firstOrNull { it.id == id } ?: return null
        val existing = workflowDao.getWorkflowById(id)
        val now = System.currentTimeMillis()
        val restored = factory.copy(
            businessId = existing?.businessId ?: "local",
            version = (existing?.version ?: 1L) + 1L,
            syncState = SyncState.WAITING,
            createdAt = existing?.createdAt ?: now,
            updatedAt = now
        )
        workflowDao.upsertWorkflow(restored)
        return restored
    }

    suspend fun deleteCustomWorkflow(id: String) {
        val existing = workflowDao.getWorkflowById(id)
        if (existing?.isSystemDefault == true) return
        workflowDao.deleteWorkflowById(id)
    }

    suspend fun resolveDefaultTransactionSteps(
        transactionType: String,
        amount: String,
        number: String,
        fallbackSteps: List<Step>
    ): Pair<String, List<Step>> {
        val workflow = workflowDao.getDefaultWorkflowByType(transactionType)
            ?: return "*171#" to fallbackSteps
        val parsed = UssdStepsParser.resolveForExecution(
            rawUssdCode = workflow.ussdCode,
            rawSteps = workflow.stepsString,
            phone = number,
            amount = amount
        )
        return when (parsed) {
            is UssdStepsParser.ParseResult.Success -> parsed.ussdCode to parsed.steps
            is UssdStepsParser.ParseResult.Error -> "*171#" to fallbackSteps
        }
    }

    private fun WorkflowEntity.toCustomUssd(): CustomUssd {
        return CustomUssd(
            id = id,
            name = name,
            stepsString = stepsString,
            sim = simSlot,
            isStepByStep = isStepByStep,
            ussdCode = ussdCode
        )
    }

    companion object {
        fun defaultSystemWorkflows(now: Long = System.currentTimeMillis()): List<WorkflowEntity> = listOf(
            WorkflowEntity(
                id = "default_cash_in",
                name = "Cash In",
                ussdCode = "*171#",
                stepsString = "3, 1, <phoneNumber>, <phoneNumber>, <amount>, <pin>",
                simSlot = 0,
                isStepByStep = true,
                isSystemDefault = true,
                transactionType = "Cash In",
                createdAt = now,
                updatedAt = now
            ),
            WorkflowEntity(
                id = "default_cash_out",
                name = "Cash Out",
                ussdCode = "*171#",
                stepsString = "2, 1, <phoneNumber>, <phoneNumber>, <amount>, <pin>",
                simSlot = 0,
                isStepByStep = true,
                isSystemDefault = true,
                transactionType = "Cash Out",
                createdAt = now,
                updatedAt = now
            ),
            WorkflowEntity(
                id = "default_airtime",
                name = "Airtime",
                ussdCode = "*171#",
                stepsString = "5, 1, 5, <amount>, <phoneNumber>, <phoneNumber>, <pin>",
                simSlot = 0,
                isStepByStep = true,
                isSystemDefault = true,
                transactionType = "Airtime",
                createdAt = now,
                updatedAt = now
            ),
            WorkflowEntity(
                id = "default_pay_merchant",
                name = "Pay Merchant",
                ussdCode = "*171#",
                stepsString = "1, 1, <phoneNumber>, <phoneNumber>, <amount>, <reference>, <pin>",
                simSlot = 0,
                isStepByStep = true,
                isSystemDefault = true,
                transactionType = "Pay Merchant",
                createdAt = now,
                updatedAt = now
            )
        )
    }
}
