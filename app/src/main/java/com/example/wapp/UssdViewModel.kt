package com.example.wapp

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel

class UssdViewModel : ViewModel() {

    private val _ussdResponse = MutableLiveData<String>()
    val ussdResponse: LiveData<String> get() = _ussdResponse

    fun postResponse(response: String) {
        _ussdResponse.postValue(response)
    }

    fun getCashInSteps(amount: String, phone: String): List<Step> {
        return listOf(
            Step(StepType.AUTO, "3"),
            Step(StepType.AUTO, "1"),
            Step(StepType.AUTO, phone),
            Step(StepType.AUTO, phone),
            Step(StepType.AUTO, amount),
            Step(StepType.PIN)
        )
    }

    fun getCashOutSteps(amount: String, phone: String): List<Step> {
        return listOf(
            Step(StepType.AUTO, "2"),
            Step(StepType.AUTO, "1"),
            Step(StepType.AUTO, phone),
            Step(StepType.AUTO, phone),
            Step(StepType.AUTO, amount),
            Step(StepType.PIN)
        )
    }

    fun getAirtimeSteps(amount: String, phone: String): List<Step> {
        return listOf(
            Step(StepType.AUTO, "5"),
            Step(StepType.AUTO, "1"),
            Step(StepType.AUTO, "5"),
            Step(StepType.AUTO, amount),
            Step(StepType.AUTO, phone),
            Step(StepType.AUTO, phone),
            Step(StepType.PIN)
        )
    }

    fun getPayMerchantSteps(amount: String, merchantNumber: String): List<Step> {
        return listOf(
            Step(StepType.AUTO, "1"),
            Step(StepType.AUTO, "1"),
            Step(StepType.AUTO, merchantNumber),
            Step(StepType.AUTO, merchantNumber),
            Step(StepType.AUTO, amount),
            Step(StepType.REFERENCE),
            Step(StepType.PIN)
        )
    }
}
