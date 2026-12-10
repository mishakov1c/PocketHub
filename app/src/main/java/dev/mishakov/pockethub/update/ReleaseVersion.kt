package dev.mishakov.pockethub.update

internal data class ReleaseVersion(
    val major: Int, val minor: Int, val patch: Int, val beta: Int?
) : Comparable<ReleaseVersion> {
    override fun compareTo(other: ReleaseVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch },
            { it.beta ?: Int.MAX_VALUE })

    companion object {
        private val pattern = Regex("""[vV]?(0|[1-9][0-9]{0,4})\.(0|[1-9][0-9]{0,4})\.(0|[1-9][0-9]{0,4})(?:-beta\.([1-9][0-9]{0,8}))?""")
        fun parse(value: String): ReleaseVersion? {
            val match = pattern.matchEntire(value.trim()) ?: return null
            val (major, minor, patch, beta) = match.destructured
            return ReleaseVersion(major.toInt(), minor.toInt(), patch.toInt(), beta.toIntOrNull())
        }
    }
}

internal data class UpdateRelease(
    val version: ReleaseVersion,
    val tag: String,
    val notes: String,
    val url: String,
    val size: Long,
    val sha256: String
)

internal fun selectUpdate(installed: ReleaseVersion, releases: List<UpdateRelease>,
                          includeBeta: Boolean): UpdateRelease? =
    releases.filter { it.version > installed && (includeBeta || it.version.beta == null) }
        .maxByOrNull { it.version }
