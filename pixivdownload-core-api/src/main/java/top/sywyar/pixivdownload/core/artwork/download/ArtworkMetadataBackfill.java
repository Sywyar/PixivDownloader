package top.sywyar.pixivdownload.core.artwork.download;

/** Fills missing fields on an existing, active artwork record. */
public interface ArtworkMetadataBackfill {

    /**
     * Checks whether a download needs metadata recovery before fetching it.
     * @param artworkId stable artwork ID
     * @return whether the active record lacks its title
     */
    boolean needsMetadata(long artworkId);

    /**
     * Rechecks eligibility under the work lock and applies the supplied Pixiv metadata.
     * @param artworkId stable artwork ID
     * @param title artwork title
     * @param authorId author ID when available
     * @param authorName author display name
     * @param xRestrict Pixiv age restriction
     * @param ai whether the work is AI generated
     * @param description artwork description
     * @param pageCount number of original pages
     */
    void fill(long artworkId, String title, Long authorId, String authorName,
              int xRestrict, boolean ai, String description, int pageCount);
}
