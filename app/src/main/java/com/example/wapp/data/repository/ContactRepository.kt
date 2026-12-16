package com.example.wapp.data.repository

import com.example.wapp.InputValidator
import com.example.wapp.data.local.SyncState
import com.example.wapp.data.local.dao.ContactDao
import com.example.wapp.data.local.entity.ContactEntity
import kotlinx.coroutines.flow.Flow
import java.util.UUID

class ContactRepository(
    private val contactDao: ContactDao
) {
    sealed class SaveResult {
        data class Success(val contact: ContactEntity) : SaveResult()
        data class ValidationError(val reason: ValidationFailure) : SaveResult()
    }

    enum class ValidationFailure {
        INVALID_NAME,
        INVALID_PHONE
    }

    fun observeContacts(businessId: String): Flow<List<ContactEntity>> {
        return contactDao.observeContacts(businessId)
    }

    suspend fun getContactsOnce(businessId: String): List<ContactEntity> {
        return contactDao.getContactsOnce(businessId)
    }

    suspend fun getContactByPhone(businessId: String, rawPhone: String): ContactEntity? {
        val normalized = normalizeContactNumber(rawPhone) ?: return null
        return contactDao.getContactByPhone(businessId, normalized)
    }

    suspend fun saveContact(
        businessId: String,
        name: String,
        rawPhone: String,
        description: String = "",
        existingId: String? = null
    ): SaveResult {
        val cleanName = name.trim()
        if (cleanName.isEmpty() || cleanName.length > 80) {
            return SaveResult.ValidationError(ValidationFailure.INVALID_NAME)
        }

        val normalizedPhone = normalizeContactNumber(rawPhone)
            ?: return SaveResult.ValidationError(ValidationFailure.INVALID_PHONE)

        val cleanDescription = description.trim().take(120)
        val now = System.currentTimeMillis()

        val existingById = if (existingId != null) contactDao.getContactById(existingId) else null
        val existingByPhone = contactDao.getContactByPhone(businessId, normalizedPhone)
        val target = existingById ?: existingByPhone

        // If renaming/updating an existing contact to a phone owned by another contact, avoid duplicate phone
        if (existingById != null && existingByPhone != null && existingByPhone.id != existingById.id) {
            contactDao.deleteById(existingByPhone.id)
        }

        val entity = ContactEntity(
            id = target?.id ?: existingId ?: UUID.randomUUID().toString(),
            businessId = businessId,
            name = cleanName,
            phone = normalizedPhone,
            description = cleanDescription,
            createdAt = target?.createdAt ?: now,
            updatedAt = now,
            syncState = SyncState.LOCAL_ONLY
        )
        contactDao.upsertContact(entity)
        return SaveResult.Success(entity)
    }

    suspend fun deleteContact(id: String) {
        contactDao.deleteById(id)
    }

    fun filterContacts(contacts: List<ContactEntity>, query: String): List<ContactEntity> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return contacts
        return contacts.filter { contact ->
            contact.name.lowercase().contains(q) ||
                contact.phone.lowercase().contains(q) ||
                contact.description.lowercase().contains(q)
        }
    }

    companion object {
        fun normalizeContactNumber(raw: String): String? {
            val phoneResult = InputValidator.validateGhanaPhone(raw)
            if (phoneResult.isValid) return phoneResult.normalizedForUssd

            val merchantResult = InputValidator.validateMerchantNumber(raw)
            if (merchantResult.isValid) return merchantResult.normalizedForUssd

            return null
        }
    }
}
