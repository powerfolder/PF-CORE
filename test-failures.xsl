<?xml version="1.0" encoding="UTF-8"?>
<!-- PFS-6189: The failed tests of a JUnit report for the build log: class, method, message and the first own lines of
     the stack, without the frames of JUnit and the JDK. -->
<xsl:stylesheet version="1.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
    <xsl:output method="text" encoding="UTF-8"/>

    <xsl:template match="/">
        <xsl:for-each select="//testcase/failure | //testcase/error">
            <xsl:value-of select="concat('FAILED ', ../@classname, '.', ../@name, ': ', @type, ': ',
                substring(@message, 1, 1000), '&#10;')"/>
            <xsl:call-template name="stack">
                <xsl:with-param name="text" select="concat(substring(., 1, 100000), '&#10;')"/>
                <!-- One recursion per line, a few thousand overflow the stack -->
                <xsl:with-param name="lines" select="300"/>
                <xsl:with-param name="left" select="8"/>
            </xsl:call-template>
        </xsl:for-each>
    </xsl:template>

    <xsl:template name="stack">
        <xsl:param name="text"/>
        <xsl:param name="lines"/>
        <xsl:param name="left"/>
        <xsl:if test="$left &gt; 0 and $lines &gt; 0 and contains($text, '&#10;')">
            <xsl:variable name="line" select="normalize-space(substring-before($text, '&#10;'))"/>
            <xsl:variable name="shown" select="starts-with($line, 'Caused by: ')
                or starts-with($line, 'at ') and contains($line, 'dal33t')"/>
            <xsl:if test="$shown">
                <xsl:value-of select="concat('    ', substring($line, 1, 1000), '&#10;')"/>
            </xsl:if>
            <xsl:call-template name="stack">
                <xsl:with-param name="text" select="substring-after($text, '&#10;')"/>
                <xsl:with-param name="lines" select="$lines - 1"/>
                <xsl:with-param name="left" select="$left - number($shown)"/>
            </xsl:call-template>
        </xsl:if>
    </xsl:template>
</xsl:stylesheet>
