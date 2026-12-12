package com.cookie.mobile

import com.cookie.mobile.generated.model.MediaError

/** Keep unknown server codes, header values and diagnostics out of the UI. */
fun MediaError.photoUploadMessage(httpStatus: Int): String = problem(httpStatus).photoUploadMessage()

fun MediaProblem.photoUploadMessage(): String = when (this) {
    MediaProblem.DAILY_UPLOAD_COUNT -> "Достигнут лимит фотографий за последние 24 часа."
    MediaProblem.DAILY_UPLOAD_BYTES -> "За последние 24 часа исчерпан лимит объёма загрузок."
    MediaProblem.UPLOAD_RATE -> "Слишком много загрузок подряд. Попробуйте чуть позже."
    MediaProblem.ACTIVE_UPLOADS -> "Дождитесь окончания текущих загрузок."
    MediaProblem.STORAGE_LIMIT -> "Для нового фото недостаточно места. Удалите ненужные фотографии."
    MediaProblem.QUOTA -> "Не удалось сохранить фото. Достигнут лимит загрузок."
    MediaProblem.CAPACITY -> "Загрузка фотографий временно недоступна."
    MediaProblem.VERIFICATION_LIMIT -> "Не удалось подтвердить загрузку. Загрузите фото заново."
    MediaProblem.UPLOAD_NOT_VERIFIED -> "Не удалось подтвердить загрузку фото. Проверьте, завершилась ли загрузка."
    MediaProblem.UPLOAD_CONFLICT -> "Эту загрузку нельзя продолжить. Начните новую загрузку фото."
    MediaProblem.FILE_TOO_LARGE -> "Выберите фотографию меньшего размера."
    MediaProblem.NETWORK -> "Не удалось загрузить фото. Проверьте подключение к интернету."
    MediaProblem.OTHER -> "Не удалось сохранить фото."
}
