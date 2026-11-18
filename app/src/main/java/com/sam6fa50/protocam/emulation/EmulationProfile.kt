package com.sam6fa50.protocam.emulation

/** Where a parameter value comes from (report tags). */
internal enum class Basis {
    /** Published by the maker or a datasheet. */
    DOC,
    /** Measured by someone, on this or a clone module. */
    MEAS,
    /** Derived from physics or other documented values. */
    PHYS,
    /** Estimated from the device class; replace by calibration. */
    EST
}

internal enum class Confidence { HIGH, MEDIUM, LOW }

/**
 * Every tunable of a camera appearance profile. Keys are the names used in
 * profile files and in `--es profile_params`. Only some are rendered yet
 * (see [PhotometricSettings]); the rest are carried so calibration and
 * sweeps can set them before the passes that use them land.
 */
internal enum class Param(val key: String, val unit: String) {
    OUTPUT_WIDTH("outputWidth", "px"),
    OUTPUT_HEIGHT("outputHeight", "px"),
    /** First active row used by the 720-row crop of the 800-row array (8 = kernel top crop, 40 = centred). */
    CROP_OFFSET_ROWS("cropOffsetRows", "px"),
    FRAME_RATE("frameRate", "fps"),
    HORIZONTAL_FOV("horizontalFov", "deg"),
    PRINCIPAL_X("principalX", "px"),
    PRINCIPAL_Y("principalY", "px"),
    K1("k1", ""),
    K2("k2", ""),
    P1("p1", ""),
    P2("p2", ""),
    F_NUMBER("fNumber", ""),
    CORNER_ILLUMINATION("cornerIllumination", "ratio"),
    PSF_SIGMA_CENTRE("psfSigmaCentre", "px"),
    PSF_SIGMA_CORNER("psfSigmaCorner", "px"),
    MONO_WEIGHT_R("monoWeightR", ""),
    MONO_WEIGHT_G("monoWeightG", ""),
    MONO_WEIGHT_B("monoWeightB", ""),
    NIR_QE_RATIO_940_850("nirQeRatio940to850", "ratio"),
    NIR_QE_850("nirQe850", "ratio"),
    GAMMA("gamma", ""),
    SHARPEN("sharpen", "0..1"),
    AE_TARGET("aeTarget", "DN8"),
    EXPOSURE_TIME("exposureTime", "ms"),
    ANALOG_GAIN("analogGain", "x"),
    FULL_WELL("fullWell", "e-"),
    READ_NOISE("readNoise", "e-"),
    CONVERSION_GAIN("conversionGain", "e-/DN10"),
    BLACK_LEVEL("blackLevel", "DN10"),
    PRNU("prnu", "ratio"),
    DSNU("dsnu", "e-"),
    DARK_CURRENT("darkCurrent", "e-/s"),
    JPEG_QUALITY("jpegQuality", "");

    companion object {
        private val byKey = entries.associateBy { it.key.lowercase() }
        fun fromKey(key: String): Param? = byKey[key.trim().lowercase()]
    }
}

internal data class ParamSpec(
    val value: Double,
    val min: Double,
    val max: Double,
    val basis: Basis,
    val confidence: Confidence
) {
    init {
        require(min <= max) { "min $min > max $max" }
    }

    fun inRange(candidate: Double): Boolean = candidate in min..max
}

/**
 * A versioned, swappable appearance profile. Calibration changes data, not
 * code: a profile file and launch extras override single values (see
 * [EmulationProfiles.resolve]). Overrides outside the documented range are
 * allowed for sweeps but reported.
 */
internal data class EmulationProfile(
    val id: String,
    val version: Int,
    val calibrated: Boolean,
    val specs: Map<Param, ParamSpec>,
    /** Values set by a file or extras, in the order applied. */
    val overrides: Map<Param, Double> = emptyMap()
) {
    init {
        require(specs.keys == Param.entries.toSet()) {
            "Profile $id is missing ${Param.entries - specs.keys}"
        }
    }

    operator fun get(param: Param): Double = overrides[param] ?: specs.getValue(param).value

    val outOfRange: List<Param>
        get() = overrides.filter { (param, value) -> !specs.getValue(param).inRange(value) }.keys.toList()

    fun withOverrides(values: Map<Param, Double>): EmulationProfile =
        copy(overrides = overrides + values)

    /** For status and evidence lines: `ov9281-b0332@1 uncalibrated overrides=[gamma=2.4]`. */
    fun compact(): String {
        val status = if (calibrated) "calibrated" else "uncalibrated"
        val set = overrides.entries.joinToString(",") { (param, value) -> "${param.key}=${format(value)}" }
        val flagged = outOfRange.takeIf { it.isNotEmpty() }
            ?.joinToString(",", prefix = " outOfRange=[", postfix = "]") { it.key }
            .orEmpty()
        return "$id@$version $status overrides=[$set]$flagged"
    }

    private fun format(value: Double): String =
        if (value == Math.rint(value)) value.toLong().toString() else value.toString()
}

internal data class ProfileResolution(
    val profile: EmulationProfile?,
    /** Rejected keys or values, in human-readable form; never fatal. */
    val problems: List<String>
)

internal object EmulationProfiles {
    private fun spec(value: Double, min: Double, max: Double, basis: Basis, confidence: Confidence) =
        ParamSpec(value, min, max, basis, confidence)

    /**
     * Arducam B0332 (OV9281, MJPEG 1280x720), uncalibrated. Values and ranges
     * from `reports/OV9281 phone emulation scoping.md`; where the report
     * gives two confidences (for example "Medium–Low"), the lower is used.
     */
    val OV9281_B0332 = EmulationProfile(
        id = "ov9281-b0332",
        version = 1,
        calibrated = false,
        specs = mapOf(
            Param.OUTPUT_WIDTH to spec(1280.0, 1280.0, 1280.0, Basis.DOC, Confidence.HIGH),
            Param.OUTPUT_HEIGHT to spec(720.0, 720.0, 800.0, Basis.DOC, Confidence.HIGH),
            Param.CROP_OFFSET_ROWS to spec(8.0, 0.0, 80.0, Basis.DOC, Confidence.LOW),
            Param.FRAME_RATE to spec(100.0, 100.0, 120.0, Basis.DOC, Confidence.MEDIUM),
            Param.HORIZONTAL_FOV to spec(70.0, 66.8, 72.7, Basis.DOC, Confidence.MEDIUM),
            Param.PRINCIPAL_X to spec(640.0, 620.0, 660.0, Basis.PHYS, Confidence.LOW),
            Param.PRINCIPAL_Y to spec(400.0, 340.0, 420.0, Basis.PHYS, Confidence.LOW),
            Param.K1 to spec(-0.10, -0.15, -0.05, Basis.EST, Confidence.LOW),
            Param.K2 to spec(0.0, -0.05, 0.05, Basis.EST, Confidence.LOW),
            Param.P1 to spec(0.0, -0.01, 0.01, Basis.EST, Confidence.LOW),
            Param.P2 to spec(0.0, -0.01, 0.01, Basis.EST, Confidence.LOW),
            Param.F_NUMBER to spec(2.8, 2.0, 2.8, Basis.DOC, Confidence.LOW),
            Param.CORNER_ILLUMINATION to spec(0.60, 0.50, 0.75, Basis.EST, Confidence.LOW),
            Param.PSF_SIGMA_CENTRE to spec(0.6, 0.5, 0.8, Basis.EST, Confidence.LOW),
            Param.PSF_SIGMA_CORNER to spec(1.0, 0.8, 1.2, Basis.EST, Confidence.LOW),
            Param.MONO_WEIGHT_R to spec(0.33, 0.25, 0.45, Basis.EST, Confidence.LOW),
            Param.MONO_WEIGHT_G to spec(0.37, 0.30, 0.50, Basis.EST, Confidence.LOW),
            Param.MONO_WEIGHT_B to spec(0.30, 0.15, 0.35, Basis.EST, Confidence.LOW),
            Param.NIR_QE_RATIO_940_850 to spec(0.45, 0.35, 0.55, Basis.PHYS, Confidence.MEDIUM),
            Param.NIR_QE_850 to spec(0.35, 0.25, 0.45, Basis.EST, Confidence.LOW),
            Param.GAMMA to spec(2.2, 1.8, 3.0, Basis.MEAS, Confidence.LOW),
            Param.SHARPEN to spec(0.5, 0.0, 1.0, Basis.MEAS, Confidence.LOW),
            Param.AE_TARGET to spec(119.0, 110.0, 128.0, Basis.EST, Confidence.LOW),
            Param.EXPOSURE_TIME to spec(10.0, 0.1, 10.0, Basis.EST, Confidence.LOW),
            Param.ANALOG_GAIN to spec(1.0, 1.0, 15.9, Basis.DOC, Confidence.MEDIUM),
            Param.FULL_WELL to spec(6300.0, 4500.0, 10000.0, Basis.PHYS, Confidence.LOW),
            Param.READ_NOISE to spec(2.5, 2.0, 6.0, Basis.PHYS, Confidence.LOW),
            Param.CONVERSION_GAIN to spec(6.5, 4.0, 10.0, Basis.PHYS, Confidence.LOW),
            Param.BLACK_LEVEL to spec(64.0, 16.0, 64.0, Basis.EST, Confidence.LOW),
            Param.PRNU to spec(0.01, 0.005, 0.02, Basis.EST, Confidence.LOW),
            Param.DSNU to spec(3.5, 2.0, 5.0, Basis.EST, Confidence.LOW),
            Param.DARK_CURRENT to spec(10.0, 5.0, 15.0, Basis.DOC, Confidence.MEDIUM),
            Param.JPEG_QUALITY to spec(85.0, 80.0, 90.0, Basis.EST, Confidence.LOW)
        )
    )

    private val builtIn = listOf(OV9281_B0332).associateBy { it.id }

    val ids: Set<String> get() = builtIn.keys

    /** Short names accepted in extras, e.g. `--es emulation_profile ov9281`. */
    fun byId(id: String): EmulationProfile? =
        builtIn[id.trim().lowercase()] ?: builtIn.values.firstOrNull { profile ->
            profile.id.substringBefore('-') == id.trim().lowercase()
        }

    /**
     * Built-in profile, then an optional profile file (`key=value` lines,
     * `#` comments), then launch extras (`key=value,key=value`): later wins.
     */
    fun resolve(id: String, fileText: String?, paramsText: String?): ProfileResolution {
        val base = byId(id)
            ?: return ProfileResolution(null, listOf("Unknown emulation profile \"$id\" (known: $ids)"))
        val problems = mutableListOf<String>()
        val fromFile = fileText?.let { parseOverrides(it.lines(), "file", problems) }.orEmpty()
        val fromExtras = paramsText?.let { parseOverrides(it.split(','), "extras", problems) }.orEmpty()
        val resolved = base.withOverrides(fromFile).withOverrides(fromExtras)
        // The output is a crop of the sensor rows; the height's range ends at the sensor height.
        val sensorRows = base.specs.getValue(Param.OUTPUT_HEIGHT).max
        val bottom = resolved[Param.CROP_OFFSET_ROWS] + resolved[Param.OUTPUT_HEIGHT]
        if (bottom > sensorRows) {
            problems += "cropOffsetRows ${resolved[Param.CROP_OFFSET_ROWS]} + outputHeight " +
                    "${resolved[Param.OUTPUT_HEIGHT]} runs past the sensor's $sensorRows rows"
        }
        return ProfileResolution(resolved, problems)
    }

    private fun parseOverrides(
        entries: List<String>,
        origin: String,
        problems: MutableList<String>
    ): Map<Param, Double> {
        val values = LinkedHashMap<Param, Double>()
        entries.map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.forEach { entry ->
            val key = entry.substringBefore('=', missingDelimiterValue = "").trim()
            val raw = entry.substringAfter('=', missingDelimiterValue = "").trim()
            val param = Param.fromKey(key)
            val value = raw.toDoubleOrNull()?.takeIf { it.isFinite() }
            when {
                key.isEmpty() -> problems += "$origin: \"$entry\" is not key=value"
                param == null -> problems += "$origin: unknown parameter \"$key\""
                value == null -> problems += "$origin: $key=\"$raw\" is not a number"
                else -> values[param] = value
            }
        }
        return values
    }
}
