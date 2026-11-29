package com.financeautomation.data.remote

import com.financeautomation.core.model.Result
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * Direct OkHttp client for Google Drive v3 REST API.
 * Interacts with Google Drive to locate or provision folders and monthly workbooks.
 */
open class GoogleDriveClient(
    private val okHttpClient: OkHttpClient,
    private val tokenProvider: TokenProvider? = null,
    private val baseUrl: String = "https://www.googleapis.com/drive/v3"
) {

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun newRequestBuilder(url: String): Request.Builder {
        val builder = Request.Builder().url(url)
        tokenProvider?.getAccessToken()?.let { token ->
            builder.header("Authorization", "Bearer $token")
        }
        return builder
    }

    /**
     * Searches for a folder with [folderName] or creates it under Drive root if not found.
     * Returns the Drive folder ID on success.
     */
    open suspend fun findOrCreateFolder(folderName: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val escapedFolderName = com.financeautomation.core.utils.SinkEscaper.driveQueryLiteral(folderName)
            val query = "(appProperties has { key='app' and value='FinanceAutomation' } or name = '$escapedFolderName') and mimeType = 'application/vnd.google-apps.folder' and trashed = false and 'me' in owners"
            val searchUrl = "$baseUrl/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", "files(id, name)")
                .addQueryParameter("spaces", "drive")
                .build()

            val searchRequest = newRequestBuilder(searchUrl.toString()).get().build()
            okHttpClient.newCall(searchRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_LIST, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to query folder '$folderName'"), apiError)
                    )
                }

                val jsonResponse = json.parseToJsonElement(bodyString).jsonObject
                val files = jsonResponse["files"]?.jsonArray
                if (!files.isNullOrEmpty()) {
                    val folderId = files[0].jsonObject["id"]?.jsonPrimitive?.content
                    if (!folderId.isNullOrBlank()) {
                        return@withContext Result.Success(folderId)
                    }
                }
            }

            // Folder does not exist, create it tagged with appProperties for reinstall recovery
            val createUrl = "$baseUrl/files"
            val requestBodyJson = """
                {
                    "name": "$folderName",
                    "mimeType": "application/vnd.google-apps.folder",
                    "appProperties": {
                        "app": "FinanceAutomation"
                    }
                }
            """.trimIndent()

            val createRequest = newRequestBuilder(createUrl)
                .post(requestBodyJson.toRequestBody(jsonMediaType))
                .build()

            okHttpClient.newCall(createRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_CREATE, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to create folder '$folderName'"), apiError)
                    )
                }

                val createdJson = json.parseToJsonElement(bodyString).jsonObject
                val createdId = createdJson["id"]?.jsonPrimitive?.content
                if (!createdId.isNullOrBlank()) {
                    Result.Success(createdId)
                } else {
                    Result.Error(IOException("Drive API returned empty folder id for '$folderName'"))
                }
            }
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * Searches for a spreadsheet named [spreadsheetName] inside parent [folderId].
     * If not found, creates a new spreadsheet inside the folder with appProperties marker.
     * Returns the spreadsheet file ID on success.
     */
    suspend fun findOrCreateSpreadsheet(
        folderId: String,
        spreadsheetName: String,
        year: Int? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            // First check if a workbook with appProperties already exists in this folder
            val resolvedYear = year ?: Regex("""\d{4}""").find(spreadsheetName)?.value?.toIntOrNull()
            val propertyQuery = if (resolvedYear != null) {
                "appProperties has { key='app' and value='FinanceAutomation' } and appProperties has { key='fiscalYear' and value='$resolvedYear' } and '$folderId' in parents and mimeType = 'application/vnd.google-apps.spreadsheet' and trashed = false and 'me' in owners"
            } else {
                val escapedSpreadsheetName = com.financeautomation.core.utils.SinkEscaper.driveQueryLiteral(spreadsheetName)
                "name = '$escapedSpreadsheetName' and '$folderId' in parents and mimeType = 'application/vnd.google-apps.spreadsheet' and trashed = false and 'me' in owners"
            }

            val searchUrl = "$baseUrl/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", propertyQuery)
                .addQueryParameter("fields", "files(id, name)")
                .addQueryParameter("spaces", "drive")
                .addQueryParameter("orderBy", "createdTime desc")
                .build()

            val searchRequest = newRequestBuilder(searchUrl.toString()).get().build()
            okHttpClient.newCall(searchRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_LIST, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to search spreadsheet in folder '$folderId'"), apiError)
                    )
                }
                val jsonResponse = json.parseToJsonElement(bodyString).jsonObject
                val files = jsonResponse["files"]?.jsonArray
                if (!files.isNullOrEmpty()) {
                    val fileId = files[0].jsonObject["id"]?.jsonPrimitive?.content
                    if (!fileId.isNullOrBlank()) {
                        return@withContext Result.Success(fileId)
                    }
                }
            }

            // Fallback: search by exact name if property search returned empty
            if (resolvedYear != null) {
                val escapedSpreadsheetName = com.financeautomation.core.utils.SinkEscaper.driveQueryLiteral(spreadsheetName)
                val nameQuery = "name = '$escapedSpreadsheetName' and '$folderId' in parents and mimeType = 'application/vnd.google-apps.spreadsheet' and trashed = false and 'me' in owners"
                val nameSearchUrl = "$baseUrl/files".toHttpUrl().newBuilder()
                    .addQueryParameter("q", nameQuery)
                    .addQueryParameter("fields", "files(id, name)")
                    .addQueryParameter("spaces", "drive")
                    .build()

                val nameRequest = newRequestBuilder(nameSearchUrl.toString()).get().build()
                okHttpClient.newCall(nameRequest).execute().use { response ->
                    val bodyString = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_LIST, response.code, bodyString)
                        return@withContext Result.Error(
                            GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to search spreadsheet by name in folder '$folderId'"), apiError)
                        )
                    }
                    val jsonResponse = json.parseToJsonElement(bodyString).jsonObject
                    val files = jsonResponse["files"]?.jsonArray
                    if (!files.isNullOrEmpty()) {
                        val fileId = files[0].jsonObject["id"]?.jsonPrimitive?.content
                        if (!fileId.isNullOrBlank()) {
                            return@withContext Result.Success(fileId)
                        }
                    }
                }
            }

            // Spreadsheet does not exist, create it with parent folder ID and appProperties
            return@withContext createSpreadsheet(folderId, spreadsheetName, resolvedYear)
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * Always creates a new spreadsheet in [folderId] without searching for an existing one.
     * The name must be unique; the caller is responsible for that.
     */
    open suspend fun createSpreadsheet(
        folderId: String,
        spreadsheetName: String,
        year: Int? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val resolvedYear = year ?: Regex("""\d{4}""").find(spreadsheetName)?.value?.toIntOrNull()
            val createUrl = "$baseUrl/files"
            val fiscalYearValue = resolvedYear?.toString() ?: ""
            val requestBodyJson = """
                {
                    "name": "$spreadsheetName",
                    "mimeType": "application/vnd.google-apps.spreadsheet",
                    "parents": ["$folderId"],
                    "appProperties": {
                        "app": "FinanceAutomation",
                        "fiscalYear": "$fiscalYearValue"
                    }
                }
            """.trimIndent()

            val createRequest = newRequestBuilder(createUrl)
                .post(requestBodyJson.toRequestBody(jsonMediaType))
                .build()

            okHttpClient.newCall(createRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_CREATE, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to create spreadsheet '$spreadsheetName'"), apiError)
                    )
                }

                val createdJson = json.parseToJsonElement(bodyString).jsonObject
                val createdId = createdJson["id"]?.jsonPrimitive?.content
                if (!createdId.isNullOrBlank()) {
                    Result.Success(createdId)
                } else {
                    Result.Error(IOException("Drive API returned empty spreadsheet id for '$spreadsheetName'"))
                }
            }
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * Searches Google Drive for an existing workbook marked with appProperties for [year].
     * Returns file ID if found, or null if no matching workbook exists.
     */
    suspend fun findWorkbookForYear(year: Int): Result<String?> = withContext(Dispatchers.IO) {
        try {
            val query = "appProperties has { key='app' and value='FinanceAutomation' } and appProperties has { key='fiscalYear' and value='$year' } and mimeType = 'application/vnd.google-apps.spreadsheet' and trashed = false and 'me' in owners"
            val searchUrl = "$baseUrl/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", "files(id, name)")
                .addQueryParameter("spaces", "drive")
                .addQueryParameter("orderBy", "createdTime desc")
                .build()

            val searchRequest = newRequestBuilder(searchUrl.toString()).get().build()
            okHttpClient.newCall(searchRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_LIST, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to find workbook for year $year"), apiError)
                    )
                }

                val jsonResponse = json.parseToJsonElement(bodyString).jsonObject
                val files = jsonResponse["files"]?.jsonArray
                if (!files.isNullOrEmpty()) {
                    val fileId = files[0].jsonObject["id"]?.jsonPrimitive?.content
                    if (!fileId.isNullOrBlank()) {
                        return@withContext Result.Success(fileId)
                    }
                }
            }

            // Fallback search by standard name FinanceYYYY
            searchSpreadsheet("Finance$year")
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * The Drive modified time of a file. A cheap check (Drive quota, not Sheets quota) that tells a routine sync
     * whether anything changed since the last full read.
     */
    open suspend fun getModifiedTime(fileId: String): Result<String?> = withContext(Dispatchers.IO) {
        try {
            val url = "$baseUrl/files/$fileId".toHttpUrl().newBuilder()
                .addQueryParameter("fields", "modifiedTime,trashed")
                .build()
            okHttpClient.newCall(newRequestBuilder(url.toString()).get().build()).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (response.code == 404) {
                    return@withContext Result.Error(SheetNotFoundException(fileId, "The workbook no longer exists"))
                }
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_LIST, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to read modified time"), apiError)
                    )
                }
                val file = json.parseToJsonElement(bodyString).jsonObject
                if (file["trashed"]?.jsonPrimitive?.content == "true") {
                    return@withContext Result.Error(SheetNotFoundException(fileId, "The workbook is in the bin"))
                }
                Result.Success(file["modifiedTime"]?.jsonPrimitive?.content)
            }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * Checks if a file exists, is accessible, and is not in the trash.
     * Calls GET $baseUrl/files/$fileId?fields=id,trashed.
     * - Returns Result.Success(false) only if trashed == true or HTTP 404.
     * - Returns Result.Success(true) if HTTP 200 and trashed == false.
     * - Returns Result.Error(exception) on every other failure (network, 5xx, 429, any 403, any other non 2xx).
     */
    open suspend fun isFileUsable(fileId: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val url = "$baseUrl/files/$fileId".toHttpUrl().newBuilder()
                .addQueryParameter("fields", "id,trashed")
                .build()
            val request = newRequestBuilder(url.toString()).get().build()
            okHttpClient.newCall(request).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (response.code == 404) {
                    return@withContext Result.Success(false)
                }
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_GET, response.code, bodyString)
                    // Only 404 and a trashed file are unusable; every other failure is reported so the caller retries
                    // and never creates a second workbook because of a quota or permission hiccup
                    return@withContext Result.Error(
                        GoogleDriveApiException(
                            response.code,
                            apiError.formatExceptionMessage("Failed to check file usability for $fileId"),
                            apiError
                        )
                    )
                }

                val jsonResponse = json.parseToJsonElement(bodyString).jsonObject
                val isTrashed = jsonResponse["trashed"]?.jsonPrimitive?.booleanOrNull ?: false
                Result.Success(!isTrashed)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * Searches Google Drive for an existing spreadsheet named [spreadsheetName] across all user spaces.
     * Returns the file ID if found, or null if no matching spreadsheet exists.
     */
    suspend fun searchSpreadsheet(spreadsheetName: String): Result<String?> = withContext(Dispatchers.IO) {
        try {
            val escapedName = com.financeautomation.core.utils.SinkEscaper.driveQueryLiteral(spreadsheetName)
            val query = "name = '$escapedName' and mimeType = 'application/vnd.google-apps.spreadsheet' and trashed = false and 'me' in owners"
            val searchUrl = "$baseUrl/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", "files(id, name)")
                .addQueryParameter("spaces", "drive")
                .build()

            val searchRequest = newRequestBuilder(searchUrl.toString()).get().build()
            okHttpClient.newCall(searchRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_LIST, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to search spreadsheet '$spreadsheetName'"), apiError)
                    )
                }

                val jsonResponse = json.parseToJsonElement(bodyString).jsonObject
                val files = jsonResponse["files"]?.jsonArray
                if (!files.isNullOrEmpty()) {
                    val fileId = files[0].jsonObject["id"]?.jsonPrimitive?.content
                    if (!fileId.isNullOrBlank()) {
                        return@withContext Result.Success(fileId)
                    }
                }
                Result.Success(null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * Uploads or updates a JSON text file in [folderId] with [fileName] and [content].
     * Creates the file if it does not exist, or updates its content if already present.
     */
    suspend fun uploadOrUpdateTextFile(
        folderId: String,
        fileName: String,
        content: String
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            // Check if file already exists in folder
            val escapedName = com.financeautomation.core.utils.SinkEscaper.driveQueryLiteral(fileName)
            val query = "name = '$escapedName' and '$folderId' in parents and trashed = false and 'me' in owners"
            val searchUrl = "$baseUrl/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", "files(id, name)")
                .addQueryParameter("spaces", "drive")
                .build()

            val searchRequest = newRequestBuilder(searchUrl.toString()).get().build()
            val existingFileId = okHttpClient.newCall(searchRequest).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_LIST, response.code, body)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to search file '$fileName' in folder '$folderId'"), apiError)
                    )
                }
                val jsonResponse = json.parseToJsonElement(body).jsonObject
                val files = jsonResponse["files"]?.jsonArray
                files?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content
            }

            val mediaType = "application/json; charset=utf-8".toMediaType()
            val requestBody = content.toRequestBody(mediaType)

            if (!existingFileId.isNullOrBlank()) {
                // Update content of existing file
                val uploadUrl = "https://www.googleapis.com/upload/drive/v3/files/$existingFileId?uploadType=media"
                val patchRequest = newRequestBuilder(uploadUrl)
                    .patch(requestBody)
                    .build()

                okHttpClient.newCall(patchRequest).execute().use { response ->
                    val bodyString = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_UPDATE, response.code, bodyString)
                        return@withContext Result.Error(
                            GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to update file"), apiError)
                        )
                    }
                    Result.Success(existingFileId)
                }
            } else {
                // Create new file with metadata
                val metadata = buildJsonObject {
                    put("name", fileName)
                    put("parents", buildJsonArray { add(folderId) })
                    put("mimeType", "application/json")
                }.toString()

                val multipartBody = okhttp3.MultipartBody.Builder()
                    .setType("multipart/related".toMediaType())
                    .addPart(metadata.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .addPart(requestBody)
                    .build()

                val createUrl = "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart"
                val postRequest = newRequestBuilder(createUrl)
                    .post(multipartBody)
                    .build()

                okHttpClient.newCall(postRequest).execute().use { response ->
                    val bodyString = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_CREATE, response.code, bodyString)
                        return@withContext Result.Error(
                            GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to create file"), apiError)
                        )
                    }
                    val jsonResponse = json.parseToJsonElement(bodyString).jsonObject
                    val newId = jsonResponse["id"]?.jsonPrimitive?.content.orEmpty()
                    Result.Success(newId)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * Copies an existing file [fileId] in Google Drive giving it [backupName].
     * Sets explicit appProperties (app=FinanceAutomationBackup, backupYear, and fiscalYear=null)
     * so that the copy is never mistaken for the live workbook.
     */
    open suspend fun copyFile(
        fileId: String,
        backupName: String,
        year: Int? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val copyUrl = "$baseUrl/files/$fileId/copy?fields=id%2Cname"
            val appPropsJson = buildString {
                append("""{"app":"FinanceAutomationBackup"""")
                if (year != null) {
                    append(""","backupYear":"$year"""")
                }
                append(""","fiscalYear":null}""")
            }
            val requestBodyJson = """{"name":"${backupName.replace("\"", "\\\"")}","appProperties":$appPropsJson}"""
            val copyRequest = newRequestBuilder(copyUrl)
                .post(requestBodyJson.toRequestBody(jsonMediaType))
                .build()

            okHttpClient.newCall(copyRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_COPY, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to copy file '$fileId' to '$backupName'"), apiError)
                    )
                }

                val jsonResponse = json.parseToJsonElement(bodyString).jsonObject
                val copiedId = jsonResponse["id"]?.jsonPrimitive?.content
                if (!copiedId.isNullOrBlank()) {
                    Result.Success(copiedId)
                } else {
                    Result.Error(IOException("Drive API returned empty id for copied file '$backupName'"))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * Finds app-made backup spreadsheets for [year] via marker properties (app=FinanceAutomationBackup).
     * Never queries or filters by name only.
     */
    open suspend fun findBackups(year: Int): Result<List<DriveBackupFile>> = withContext(Dispatchers.IO) {
        try {
            val query = "appProperties has { key='app' and value='FinanceAutomationBackup' } and mimeType = 'application/vnd.google-apps.spreadsheet' and trashed = false and 'me' in owners"
            val searchUrl = "$baseUrl/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", "files(id, name, parents, appProperties)")
                .addQueryParameter("spaces", "drive")
                .build()

            val searchRequest = newRequestBuilder(searchUrl.toString()).get().build()
            okHttpClient.newCall(searchRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_LIST, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to find backups for year $year"), apiError)
                    )
                }

                val jsonResponse = json.parseToJsonElement(bodyString).jsonObject
                val files = jsonResponse["files"]?.jsonArray.orEmpty()
                val yearStr = year.toString()
                val resultList = mutableListOf<DriveBackupFile>()
                for (fileElem in files) {
                    val fileObj = fileElem.jsonObject
                    val fileId = fileObj["id"]?.jsonPrimitive?.content ?: continue
                    val fileName = fileObj["name"]?.jsonPrimitive?.content.orEmpty()
                    val parentsList = fileObj["parents"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content }.orEmpty()
                    val appProps = fileObj["appProperties"]?.jsonObject
                    val backupYear = appProps?.get("backupYear")?.jsonPrimitive?.content
                    if (backupYear == yearStr || (backupYear == null && fileName.contains("Finance$yearStr"))) {
                        resultList.add(DriveBackupFile(fileId, fileName, parentsList))
                    }
                }
                Result.Success(resultList)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * Searches for a folder named 'Archive' inside [parentFolderId].
     * Creates it if missing inside [parentFolderId].
     */
    open suspend fun findOrCreateArchiveFolder(parentFolderId: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val query = "name = 'Archive' and '$parentFolderId' in parents and mimeType = 'application/vnd.google-apps.folder' and trashed = false and 'me' in owners"
            val searchUrl = "$baseUrl/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", "files(id, name)")
                .addQueryParameter("spaces", "drive")
                .build()

            val searchRequest = newRequestBuilder(searchUrl.toString()).get().build()
            okHttpClient.newCall(searchRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_LIST, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to query Archive folder in '$parentFolderId'"), apiError)
                    )
                }

                val jsonResponse = json.parseToJsonElement(bodyString).jsonObject
                val files = jsonResponse["files"]?.jsonArray
                if (!files.isNullOrEmpty()) {
                    val folderId = files[0].jsonObject["id"]?.jsonPrimitive?.content
                    if (!folderId.isNullOrBlank()) {
                        return@withContext Result.Success(folderId)
                    }
                }
            }

            // Folder does not exist, create it inside parentFolderId
            val createUrl = "$baseUrl/files"
            val requestBodyJson = """
                {
                    "name": "Archive",
                    "mimeType": "application/vnd.google-apps.folder",
                    "parents": ["$parentFolderId"],
                    "appProperties": {
                        "app": "FinanceAutomationArchive"
                    }
                }
            """.trimIndent()

            val createRequest = newRequestBuilder(createUrl)
                .post(requestBodyJson.toRequestBody(jsonMediaType))
                .build()

            okHttpClient.newCall(createRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_CREATE, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to create Archive folder in '$parentFolderId'"), apiError)
                    )
                }

                val createdJson = json.parseToJsonElement(bodyString).jsonObject
                val createdId = createdJson["id"]?.jsonPrimitive?.content
                if (!createdId.isNullOrBlank()) {
                    Result.Success(createdId)
                } else {
                    Result.Error(IOException("Drive API returned empty folder id for Archive folder"))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * Marks a workbook that was replaced by a newer one: its fiscalYear property becomes "superseded", so a later
     * search by year finds only the current workbook. The file itself is not touched otherwise.
     */
    open suspend fun markWorkbookSuperseded(fileId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val request = newRequestBuilder("$baseUrl/files/$fileId")
                .patch("""{"appProperties":{"fiscalYear":"superseded"}}""".toRequestBody(jsonMediaType))
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val bodyString = response.body?.string().orEmpty()
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_UPDATE, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to mark workbook superseded"), apiError)
                    )
                }
                Result.Success(Unit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Error(e)
        }
    }

    /**
     * Moves [fileId] into [newParentId] by adding [newParentId] and removing [removeParentId].
     */
    open suspend fun moveFile(
        fileId: String,
        newParentId: String,
        removeParentId: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val urlBuilder = "$baseUrl/files/$fileId".toHttpUrl().newBuilder()
                .addQueryParameter("addParents", newParentId)
            if (!removeParentId.isNullOrBlank()) {
                urlBuilder.addQueryParameter("removeParents", removeParentId)
            }
            val request = newRequestBuilder(urlBuilder.build().toString())
                .patch("{}".toRequestBody(jsonMediaType))
                .build()

            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val bodyString = response.body?.string().orEmpty()
                    val apiError = GoogleApiError.parse(GoogleEndpoint.DRIVE_FILES_UPDATE, response.code, bodyString)
                    return@withContext Result.Error(
                        GoogleDriveApiException(response.code, apiError.formatExceptionMessage("Failed to move file '$fileId' to '$newParentId'"), apiError)
                    )
                }
                Result.Success(Unit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Error(e)
        }
    }
}

data class DriveBackupFile(
    val id: String,
    val name: String,
    val parents: List<String> = emptyList()
)
