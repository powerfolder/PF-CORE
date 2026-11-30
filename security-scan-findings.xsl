<?xml version="1.0" encoding="UTF-8"?>
<!-- One line per vulnerability with a CVSS score at or above the threshold, worst severity first. Suppressed ones sit
     in suppressedVulnerabilities and stay out. Element names by local name: the report namespace changes with the
     dependency-check version. -->
<xsl:stylesheet version="1.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
    <xsl:output method="text" encoding="UTF-8"/>
    <xsl:param name="threshold" select="7"/>

    <xsl:variable name="lower" select="'abcdefghijklmnopqrstuvwxyz'"/>
    <xsl:variable name="upper" select="'ABCDEFGHIJKLMNOPQRSTUVWXYZ'"/>

    <xsl:template match="/">
        <xsl:for-each select="//*[local-name()='dependency']/*[local-name()='vulnerabilities']
            /*[local-name()='vulnerability'][.//*[local-name()='baseScore' or local-name()='score']
            [number(.) &gt;= number($threshold)]]">
            <xsl:sort select="string-length(substring-before('CRITICAL|HIGH|MEDIUM|LOW|',
                concat(translate(*[local-name()='severity'], $lower, $upper), '|')))" data-type="number"/>
            <xsl:sort select="../../*[local-name()='fileName']"/>
            <xsl:variable name="severity" select="translate(*[local-name()='severity'], $lower, $upper)"/>
            <xsl:variable name="score">
                <xsl:for-each select=".//*[local-name()='baseScore' or local-name()='score'][number(.) = number(.)]">
                    <xsl:sort select="number(.)" data-type="number" order="descending"/>
                    <xsl:if test="position() = 1"><xsl:value-of select="number(.)"/></xsl:if>
                </xsl:for-each>
            </xsl:variable>
            <xsl:value-of select="substring(concat($severity, '        '), 1, 8)"/>
            <xsl:value-of select="concat(' ', $score, '  ', *[local-name()='name'], '  (',
                ../../*[local-name()='fileName'], ')&#10;')"/>
        </xsl:for-each>
    </xsl:template>
</xsl:stylesheet>
