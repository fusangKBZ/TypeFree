package com.typefree.ime.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

/**
 * Strictly local-only Android Contacts display-name reader.
 *
 * Security & privacy contract:
 * - Only queries `ContactsContract.Contacts.DISPLAY_NAME_PRIMARY` (never phone numbers,
 *   emails, addresses, notes, or call logs).
 * - Data is returned in-memory only for local Hanzi -> Pinyin conversion into
 *   `filesDir/rime/shared/cn_dicts/user_contacts.dict.yaml` (excluded from cloud backup).
 * - Never uploaded, never sent to ASR/LLM prompts, never written to voice hotwords.
 */
object LocalContactsReader {

    fun hasReadContactsPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun readDisplayNames(context: Context): List<String> {
        if (!hasReadContactsPermission(context)) {
            throw SecurityException("缺少通讯录读取权限 (READ_CONTACTS)")
        }
        val names = ArrayList<String>(128)
        val projection = arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
        context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            projection,
            "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} IS NOT NULL",
            null,
            null
        )?.use { cursor ->
            val colIdx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
            if (colIdx >= 0) {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(colIdx)?.trim()
                    if (!name.isNullOrEmpty()) {
                        names.add(name)
                    }
                }
            }
        }
        return names
    }
}
