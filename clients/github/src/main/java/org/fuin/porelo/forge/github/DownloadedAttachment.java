package org.fuin.porelo.forge.github;

/**
 * What a download wrote.
 *
 * @param contentType the file's media type as GitHub names it, in lower case and without parameters
 * @param bytes how many bytes were written
 */
public record DownloadedAttachment(String contentType, long bytes) {}
