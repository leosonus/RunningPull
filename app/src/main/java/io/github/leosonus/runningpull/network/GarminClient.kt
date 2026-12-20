package io.github.leosonus.runningpull.network

import android.util.Log
import org.json.JSONArray
import java.time.LocalDate
import java.util.zip.ZipInputStream
/** Garmin API 호출 실패 전반. */
open class GarminApiException(message: String) : Exception(message)

/** 세션이 만료돼(401/403, 또는 로그인 페이지로 리다이렉트) 재로그인이 필요한 상황. 재시도해도 소용없다. */
class GarminAuthException(message: String) : GarminApiException(message)

/** 네트워크가 끊겼거나 서버가 일시적으로 실패한 상황. 잠시 뒤 재시도할 가치가 있다. */
class GarminNetworkException(message: String) : GarminApiException(message)

/** 지표 값 하나와 그 값이 **실제로 측정된 날짜**. 러닝 날짜와 몇 달 차이 날 수 있다. */
data class DatedValue(val value: Double, val measuredDate: String)

/** 지정 시점의 LT 심박수/속도. `measuredDate`는 이 값이 측정된 날. */
data class LactateThreshold(
    val heartRate: Double?,
    val speedMps: Double?,
    val measuredDate: String?
)

/** 지정 시점의 러닝 젖산 역치 파워. `measuredDate`는 이 값이 측정된 날. */
data class ThresholdPower(
    val watts: Double?,
    val wattsPerKg: Double?,
    val measuredDate: String?
)

data class GarminActivity(
    val id: Long,
    val name: String,
    val startTimeLocal: String,
    val typeKey: String
) {
    val isRunning: Boolean get() = typeKey.contains("running", ignoreCase = true)
}

/**
 * Garmin 엔드포인트를 부르고 응답을 해석한다. 요청을 실제로 어떻게 보내는지는 [transport]가 정한다:
 * - [GarminTokenTransport] — 모바일 앱 토큰으로 `connectapi.garmin.com` 직접 호출 (기본)
 * - [GarminWebBridge] — 로그인된 숨은 WebView 안의 fetch (토큰 발급이 안 될 때의 예비 경로)
 *
 * 두 호스트는 같은 서비스라 응답 모양이 같다(2026-12-20 실측). 그래서 해석 코드는 하나로 둔다.
 */
class GarminClient(private val transport: GarminTransport) {

    private suspend fun fetchActivitiesPage(
        limit: Int,
        start: Int,
        startDate: String? = null,
        endDate: String? = null
    ): List<GarminActivity> {
        val dateQuery = if (startDate != null && endDate != null) {
            "&startDate=$startDate&endDate=$endDate"
        } else {
            ""
        }
        val path = "activitylist-service/activities/search/activities" +
            "?limit=$limit&start=$start$dateQuery"
        val body = transport.getText(path)
        val array = try {
            JSONArray(body)
        } catch (e: Exception) {
            throw GarminApiException("활동 목록 응답을 해석하지 못했습니다: ${e.message}")
        }
        return (0 until array.length()).map { i ->
            val obj = array.getJSONObject(i)
            val typeKey = obj.optJSONObject("activityType")?.optString("typeKey", "") ?: ""
            GarminActivity(
                id = obj.getLong("activityId"),
                name = obj.optString("activityName", ""),
                startTimeLocal = obj.optString("startTimeLocal", ""),
                typeKey = typeKey
            )
        }
    }

    /**
     * 지정한 날짜(yyyy-MM-dd, 기기 로컬 기준)에 시작한 활동을 찾는다.
     *
     * 예전에는 최신순 목록을 페이지네이션하며 훑었는데, 그러면 **최근 400건(20건×20페이지) 안에
     * 든 날짜만** 조회할 수 있었다. 하루에 활동을 여러 건 기록하면(웜업/인터벌/쿨다운을 따로
     * 남기는 식) 몇 달치가 금방 400건을 넘어서, 그보다 오래된 날짜는 목록에 닿기도 전에 루프가
     * 끝나 **"기록된 러닝이 없습니다"로 표시됐다**(실측: 2026년 2월 이전이 전부 그랬다).
     *
     * `startDate`/`endDate` 쿼리로 서버에서 직접 거르도록 바꿔서, 날짜가 아무리 오래돼도
     * 요청 한 번이면 된다. 이 API 계열에는 날짜를 받고도 무시하는 엔드포인트가 실제로 있어
     * (`maxmet/latest/{date}`) **실측으로 동작을 확인했다.**
     *
     * 서버가 **로컬 날짜** 기준으로 거른다는 것도 확인했다 — 2026-08-24 06:42(로컬,
     * = 08-23T21:42Z) 러닝이 08-24 쿼리에 정상 포함됐다. 그래도 `startTimeLocal` 재확인은
     * 남겨둔다(서버 판정이 달라져도 엉뚱한 날짜가 섞이지 않도록).
     */
    suspend fun fetchActivitiesForDate(date: String): List<GarminActivity> =
        fetchActivitiesPage(SINGLE_DAY_LIMIT, start = 0, startDate = date, endDate = date)
            .filter { it.startTimeLocal.startsWith(date) }

    /**
     * 활동의 원본 파일(.fit)을 내려받는다. Garmin은 zip으로 감싸서 내려주는 경우가 있어
     * zip이면 안의 첫 .fit 항목을 풀어서 반환한다.
     */
    suspend fun downloadFitFile(activityId: Long): ByteArray {
        val path = "download-service/files/activity/$activityId"
        val bytes = transport.getBytes(path)
        if (bytes.isEmpty()) throw GarminApiException("내려받은 파일이 비어 있습니다")

        val isZip = bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
        if (!isZip) return bytes

        ZipInputStream(bytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name.endsWith(".fit", ignoreCase = true)) {
                    return zip.readBytes()
                }
                entry = zip.nextEntry
            }
        }
        throw GarminApiException("zip 안에서 .fit 파일을 찾지 못했습니다")
    }

    /**
     * 지정한 날짜 **시점의** VO2max 추정치. fit 파일에는 없는 값이라 별도 조회가 필요하다.
     *
     * 함정 둘:
     * - `maxmet/latest/{date}`는 이름과 달리 **날짜를 무시하고 현재값**을 준다(실측: 3월 날짜로
     *   불러도 8월 값이 왔다). 절대 쓰면 안 된다.
     * - `daily/{date}/{date}`처럼 하루로 잡으면 그날 갱신이 없었을 때 빈 배열이 온다.
     *
     * 그래서 조금 소급한 범위로 조회하고 날짜 이전의 마지막 값을 고른다. VO2max는 LT와 달리
     * 러닝할 때마다 거의 갱신되므로 1년까지 볼 필요 없이 90일이면 충분하다(응답 크기도 아낀다).
     */
    suspend fun fetchVo2Max(date: String): DatedValue? {
        val start = LocalDate.parse(date).minusDays(VO2MAX_LOOKBACK_DAYS).toString()
        val path = "metrics-service/metrics/maxmet/daily/$start/$date"
        val body = transport.getText(path)

        val array = try {
            JSONArray(body)
        } catch (e: Exception) {
            Log.d(TAG, "vo2max 응답 파싱 실패: ${e.message}")
            return null
        }

        var latest: DatedValue? = null
        for (i in 0 until array.length()) {
            val generic = array.optJSONObject(i)?.optJSONObject("generic") ?: continue
            val calendarDate = generic.optString("calendarDate", "")
            val value = generic.opt("vo2MaxValue") ?: generic.opt("vo2MaxPreciseValue")
            if (calendarDate.isBlank() || value !is Number) continue
            if (latest == null || calendarDate > latest.measuredDate) {
                latest = DatedValue(value.toDouble(), calendarDate)
            }
        }
        return latest
    }

    /**
     * 지정한 날짜 **시점의** 지표 하나를 가져온다.
     *
     * LT류는 매일 측정되는 값이 아니라 조건을 만족하는 러닝을 했을 때만 갱신된다. 그래서 날짜
     * 하루로 범위를 잡으면 대부분 빈 배열이 온다(실측: 3월 한 달에 4일, 2025년 11월에 6일뿐).
     * 그 시점에 유효했던 값을 알려면 **1년을 소급한 범위로 조회해 날짜 이전의 마지막 값**을
     * 골라야 한다. 범위 끝이 date이므로 응답의 모든 항목은 date 이하이고, `from`이 가장 늦은
     * 항목이 곧 "그때 유효했던 값"이다.
     *
     * 응답 형태: `[{"from":"2026-03-15","until":"...","series":"running","value":310.0,...}, ...]`
     */
    private suspend fun fetchStatAsOf(metric: String, date: String, query: String): DatedValue? {
        val start = LocalDate.parse(date).minusYears(1).toString()
        val path = "biometric-service/stats/$metric" +
            "/range/$start/$date?$query"
        val body = transport.getText(path)

        val array = try {
            JSONArray(body)
        } catch (e: Exception) {
            Log.d(TAG, "$metric 응답 파싱 실패: ${e.message}")
            return null
        }

        var latest: DatedValue? = null
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val from = item.optString("from", "")
            val value = item.opt("value")
            if (from.isBlank() || value !is Number) continue
            // ISO 날짜라 문자열 비교로 최신 판별이 된다.
            if (latest == null || from > latest.measuredDate) {
                latest = DatedValue(value.toDouble(), from)
            }
        }
        return latest
    }

    /**
     * 지정한 날짜 시점의 LT 심박수/페이스를 가져온다.
     *
     * 예전에는 날짜 없는 `latestLactateThreshold`를 써서 **몇 달 전 러닝에도 현재 LT가 붙는**
     * 문제가 있었다. 실측으로 3월 LT 심박수는 176~178, 현재는 173으로 실제로 다르다.
     */
    suspend fun fetchLactateThreshold(date: String): LactateThreshold {
        val heartRate = fetchStatAsOf("lactateThresholdHeartRate", date, LT_QUERY)
        val speed = fetchStatAsOf("lactateThresholdSpeed", date, LT_QUERY)
        return LactateThreshold(
            heartRate = heartRate?.value,
            // 원본값은 실제 m/s의 1/10로 내려온다(예: 0.40이면 실제 4.0m/s). 보정해서 반환한다.
            // 날짜별 엔드포인트도 같은 스케일임을 실측으로 확인했다.
            speedMps = speed?.value?.times(10),
            measuredDate = heartRate?.measuredDate ?: speed?.measuredDate
        )
    }

    /**
     * 러닝 심박 존 계산에 쓰이는 최대심박수(`maxHeartRateUsed`). 프로필 화면(더보기 → 사용자
     * 설정 → 심박수)에 보이는 값과 근접하지만, 이 엔드포인트는 zone 계산에 실제로 쓰인 값을
     * 돌려주는 것이라 완전히 같지는 않을 수 있다(실측: 화면 191, 이 값 189 — 2bpm 차이).
     * `lactateThresholdHeartRateUsed`가 이미 검증된 LT 심박수와 정확히 일치하는 것으로
     * 이 엔드포인트 자체는 맞는 데이터임을 확인했다(2026-08-25).
     *
     * VO2max/LT와 달리 **날짜 파라미터가 없다** — 항상 현재 설정값만 조회 가능하다. 그래서
     * `measuredDate`를 못 채운다(과거 러닝에 현재 설정을 붙이는 셈이지만, 대안이 없다).
     */
    suspend fun fetchMaximumHeartRate(): Double? {
        val body = transport.getText("biometric-service/heartRateZones")

        val array = try {
            JSONArray(body)
        } catch (e: Exception) {
            Log.d(TAG, "heartRateZones 응답 파싱 실패: ${e.message}")
            return null
        }

        for (i in 0 until array.length()) {
            val entry = array.optJSONObject(i) ?: continue
            if (!entry.optString("sport", "").equals("RUNNING", ignoreCase = true)) continue
            val value = entry.opt("maxHeartRateUsed")
            if (value is Number) return value.toDouble()
        }
        return null
    }

    /** 지정한 날짜 시점의 러닝 젖산 역치 파워(FTP, W / W/kg)를 가져온다. */
    suspend fun fetchLactateThresholdPower(date: String): ThresholdPower {
        val watts = fetchStatAsOf("functionalThresholdPower", date, POWER_QUERY)
        val perKg = fetchStatAsOf("powerToWeight", date, POWER_QUERY)
        return ThresholdPower(
            watts = watts?.value,
            wattsPerKg = perKg?.value,
            measuredDate = watts?.measuredDate ?: perKg?.measuredDate
        )
    }

    companion object {
        private const val TAG = "GarminClient"

        // 웹이 실제로 쓰는 쿼리 그대로. sport 값의 대소문자가 지표마다 다르니 건드리지 말 것
        // (LT는 RUNNING, 파워는 Running).
        private const val LT_QUERY = "aggregation=daily&aggregationStrategy=LATEST&sport=RUNNING"
        private const val POWER_QUERY = "aggregation=daily&sport=Running"
        private const val VO2MAX_LOOKBACK_DAYS = 90L

        /** 하루치 활동을 한 번에 받기 위한 상한. 하루에 이만큼 기록하는 일은 없다. */
        private const val SINGLE_DAY_LIMIT = 100
    }
}
