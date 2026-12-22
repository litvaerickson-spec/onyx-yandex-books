package com.onyx.yandexbooks.core.api;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Дословные серверно-разрешённые (whitelisted) GraphQL-документы официального клиента v6.89
 * и фабрики JSON-переменных к ним. Не менять пробелы и фрагменты внутри строк запросов!
 */
public final class GraphQLQueries {

    private GraphQLQueries() {}

    public static final String PROGRESS_UPDATED =
            "mutation ProgressUpdated($textbookProgresses: [TextbookProgressUpdatedInput!], $textSerialProgresses: [TextSerialProgressUpdatedInput!], $audiobookProgresses: [AudiobookProgressUpdatedInput!], $comicbookProgresses: [ComicbookProgressUpdatedInput!]) { progressUpdated(textbookProgresses: $textbookProgresses, textSerialProgresses: $textSerialProgresses, audiobookProgresses: $audiobookProgresses, comicbookProgresses: $comicbookProgresses) { value } }";

    public static final String GET_CONTENTS_FROM_TIMESTAMP =
            "query GetContentsFromTimestamp($query: SyncParamsInput!) { contentsFromTimestamp(query: $query) { cursor lastSyncServerTimestamp page { __typename ...AudioBookSyncItem ...TextBookSyncItem ...TextSerialSyncItem ...ComicBookSyncItem } } }  fragment AudioDocumentPosition on AudioDocumentPosition { listenedAt seconds trackNumber }  fragment progressFragment on Progress { finished inLibrary progress isPublic }  fragment AudioBookSyncItem on AudioBook { book { uuid initUuid } document { uuid currentPosition { __typename ...AudioDocumentPosition } } progress { __typename ...progressFragment } }  fragment cfiFragment on Cfi { start end }  fragment TextDocumentPosition on TextDocumentPosition { cfi { __typename ...cfiFragment } readAt }  fragment TextBookSyncItem on TextBook { book { uuid initUuid } document { uuid currentPosition { __typename ...TextDocumentPosition } } progress { __typename ..." +
            "progressFragment } }  fragment TextSerialSyncItem on TextSerial { book { uuid initUuid } currentEpisode { uuid document { uuid currentPosition { __typename ...TextDocumentPosition } } position } progress { __typename ...progressFragment } }  fragment ComicDocumentPosition on ComicDocumentPosition { pageNumber viewedAt }  fragment ComicBookSyncItem on ComicBook { book { uuid initUuid } document { uuid currentPosition { __typename ...ComicDocumentPosition } } progress { __typename ...progressFragment } }";

    public static final String TEXT_BOOK_CURRENT_PROGRESS =
            "query TextBookCurrentProgress($uuid: ID!) { textBook(uuid: $uuid) { __typename ...TextBookSyncItem } }  fragment cfiFragment on Cfi { start end }  fragment TextDocumentPosition on TextDocumentPosition { cfi { __typename ...cfiFragment } readAt }  fragment progressFragment on Progress { finished inLibrary progress isPublic }  fragment TextBookSyncItem on TextBook { book { uuid initUuid } document { uuid currentPosition { __typename ...TextDocumentPosition } } progress { __typename ...progressFragment } }";

    public static final String USER_LIBRARY_CARDS =
            "query UserLibraryCards($params: UserLibraryParamsInput!) { user(login: null) { library { libraryCards(params: $params) { __typename ...librarySnippetLibraryCardsPageFragment } } } }  fragment baseLibraryCardFragment on LibraryCard { uuid status updatedAt isPublic ownerType finishedAt isFinished progress }  fragment coverFragment on Cover { url ratio backgroundColorHex }  fragment personNameFragment on Person { name uuid }  fragment bookFragment on Book { name cover { __typename ...coverFragment } uuid initUuid authors { __typename ...personNameFragment } }  fragment snippetBookWithoutSubscriptionLevelsFragment on Book { __typename ...bookFragment auditory { total } }  fragment narratorsAudioBookFragment on AudioBook { narrators { __typename ...personNameFragment } }  fragment progressFragment on Progress { finished inLibrary progress isPublic }  fragment progressAudioBookFragment on Audi" +
            "oBook { progress { __typename ...progressFragment } }  fragment subscriptionsFragment on Availability { subscriptions { types } }  fragment ageRestrictionFragment on Availability { ageRestriction { name value } }  fragment snippetAudioBookWithoutSubscriptionLevelsFragment on AudioBook { __typename book { __typename ...snippetBookWithoutSubscriptionLevelsFragment } ...narratorsAudioBookFragment ...progressAudioBookFragment availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } }  fragment availabilityFragment on Availability { ageRestriction { name value } state { __typename ... on Available { accessInfo { type } expiredAt availableUntilWithGracePeriod } ... on Unavailable { reason } } }  fragment availabilitySnippetAudioBookWithoutSubscriptionLevelsFragment on AudioBook { __typename ...snippetAudioBookWithoutSubscriptionLevelsFragment availability { __typename ..." +
            "availabilityFragment } }  fragment librarySnippetAudioBookFragment on AudioBook { __typename ...availabilitySnippetAudioBookWithoutSubscriptionLevelsFragment isCanRecap }  fragment progressComicBookFragment on ComicBook { progress { __typename ...progressFragment } }  fragment snippetComicBookWithoutSubscriptionLevelsFragment on ComicBook { __typename book { __typename ...snippetBookWithoutSubscriptionLevelsFragment } ...progressComicBookFragment availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } }  fragment availabilitySnippetComicBookWithoutSubscriptionLevelsFragment on ComicBook { __typename ...snippetComicBookWithoutSubscriptionLevelsFragment availability { __typename ...availabilityFragment } }  fragment librarySnippetComicBookFragment on ComicBook { __typename ...availabilitySnippetComicBookWithoutSubscriptionLevelsFragment }  fragment progressTextBookFr" +
            "agment on TextBook { progress { __typename ...progressFragment } }  fragment snippetTextBookWithoutSubscriptionLevelsFragment on TextBook { __typename book { __typename ...snippetBookWithoutSubscriptionLevelsFragment } availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } ...progressTextBookFragment }  fragment availabilitySnippetTextBookWithoutSubscriptionLevelsFragment on TextBook { __typename ...snippetTextBookWithoutSubscriptionLevelsFragment availability { __typename ...availabilityFragment } }  fragment librarySnippetTextBookFragment on TextBook { __typename ...availabilitySnippetTextBookWithoutSubscriptionLevelsFragment isCanRecap }  fragment textSerialFragment on TextSerial { availability { __typename ...ageRestrictionFragment } book { __typename ...bookFragment } }  fragment episodesTextSerialFragment on TextSerial { episodes { total } }  fragment snippe" +
            "tTextSerialWithoutSubscriptionLevelsFragment on TextSerial { __typename book { __typename ...snippetBookWithoutSubscriptionLevelsFragment } availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } ...textSerialFragment ...episodesTextSerialFragment }  fragment availabilitySnippetTextSerialWithoutSubscriptionLevelsFragment on TextSerial { __typename ...snippetTextSerialWithoutSubscriptionLevelsFragment availability { __typename ...availabilityFragment } }  fragment librarySnippetTextSerialFragment on TextSerial { __typename ...availabilitySnippetTextSerialWithoutSubscriptionLevelsFragment currentEpisode { uuid } }  fragment librarySnippetLibraryCardFragment on LibraryCard { __typename ...baseLibraryCardFragment items { __typename ... on AudioBook { __typename ...librarySnippetAudioBookFragment } ... on ComicBook { __typename ...librarySnippetComicBookFragment } ... o" +
            "n TextBook { __typename ...librarySnippetTextBookFragment } ... on TextSerial { __typename ...librarySnippetTextSerialFragment } } }  fragment librarySnippetLibraryCardsPageFragment on LibraryCardsPage { cursor count page { __typename ...librarySnippetLibraryCardFragment } }";

    public static final String USER_LIBRARY =
            "query UserLibrary($login: String!, $params: UserLibraryBooksParamsInput!) { user(login: $login) { library { books(params: $params) { cursor page { __typename ...availabilitySnippetTextBookFragment ...availabilitySnippetTextSerialFragment ...availabilitySnippetAudioBookFragment ...availabilitySnippetComicBookFragment } } } } }  fragment coverFragment on Cover { url ratio backgroundColorHex }  fragment personNameFragment on Person { name uuid }  fragment bookFragment on Book { name cover { __typename ...coverFragment } uuid initUuid authors { __typename ...personNameFragment } }  fragment subscriptionLevelsFragment on Book { subscriptionLevels }  fragment snippetBookFragment on Book { __typename ...bookFragment ...subscriptionLevelsFragment auditory { total } }  fragment subscriptionsFragment on Availability { subscriptions { types } }  fragment ageRestrictionFragment on Availability { ageRestriction { name value } }  fragment progressFragment on Progress { finished inLibrary progress isPublic }  fragment progressTextBookFragment on TextBook { progress { __typename ...progressFragment } }  fragment snippetTextBookFragment on TextBook { __typename book { __typename ...snippetBookFragment } availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } ...progressTextBookFragment }  fragment availabilityFragment on Availability { ageRestriction { name value } state { __typename ... on Available { accessInfo { type } expiredAt availableUntilWithGracePeriod } ... on Unavailable { reason } } }  fragment availabilitySnippetTextBookFragment on TextBook { __typename ...snippetTextBookFragment availability { __typename ...availabilityFragment } }  fragment textSerialFragment on TextSerial { availability { __typename ...ageRestrictionFragment } book { __typename ...bookFragment } }  fragment episodesTextSerialFragment on TextSerial { episodes { total } }  fragment snippetTextSerialFragment on TextSerial { __typename book { __typename ...snippetBookFragment } availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } ...textSerialFragment ...episodesTextSerialFragment }  fragment availabilitySnippetTextSerialFragment on TextSerial { __typename ...snippetTextSerialFragment availability { __typename ...availabilityFragment } }  fragment narratorsAudioBookFragment on AudioBook { narrators { __typename ...personNameFragment } }  fragment progressAudioBookFragment on AudioBook { progress { __typename ...progressFragment } }  fragment snippetAudioBookFragment on AudioBook { __typename book { __typename ...snippetBookFragment } ...narratorsAudioBookFragment ...progressAudioBookFragment availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } }  fragment availabilitySnippetAudioBookFragment on AudioBook { __typename ...snippetAudioBookFragment availability { __typename ...availabilityFragment } }  fragment progressComicBookFragment on ComicBook { progress { __typename ...progressFragment } }  fragment snippetComicBookFragment on ComicBook { __typename book { __typename ...snippetBookFragment } ...progressComicBookFragment availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } }  fragment availabilitySnippetComicBookFragment on ComicBook { __typename ...snippetComicBookFragment availability { __typename ...availabilityFragment } }";

    public static final String PROFILE_SUBS_COUNT_AGE_RESTRICTION =
            "query ProfileSubsCountAgeRestriction { profile { personSubscriptionsCount userAgeRestriction { name maxAge } } }";

    public static final String PROFILE_SUBSCRIPTIONS =
            "query ProfileSubscriptions($subscriptionParams: SubscriptionParamsInput!) { profile { subscriptions(subscriptionParams: $subscriptionParams) { cursor page { __typename ...personFragment ...subscriptionPersonFragment } } } }  fragment coverFragment on Cover { url ratio backgroundColorHex }  fragment personFragment on Person { avatar { __typename ...coverFragment } name uuid worksCount roles }  fragment subscriptionPersonFragment on Person { subscription { muted } }";

    public static final String SUBSCRIBE_ON_SOURCE =
            "mutation SubscribeOnSource($source: Source!, $uuid: ID!) { subscribe(uuid: $uuid, source: $source) { muted } }";

    public static final String UNSUBSCRIBE_FROM_SOURCE =
            "mutation UnsubscribeFromSource($source: Source!, $uuid: ID!) { unsubscribe(uuid: $uuid, source: $source) { value } }";

    public static final String SERIES_PARTS =
            "query SeriesParts($uuid: ID!, $params: SeriesItemsParamsInput!) { series(uuid: $uuid) { items(params: $params) { page { __typename ...seriesItemFragment } cursor } } }  fragment coverFragment on Cover { url ratio backgroundColorHex }  fragment personNameFragment on Person { name uuid }  fragment bookFragment on Book { name cover { __typename ...coverFragment } uuid initUuid authors { __typename ...personNameFragment } }  fragment subscriptionLevelsFragment on Book { subscriptionLevels }  fragment snippetBookFragment on Book { __typename ...bookFragment ...subscriptionLevelsFragment auditory { total } }  fragment subscriptionsFragment on Availability { subscriptions { types } }  fragment ageRestrictionFragment on Availability { ageRestriction { name value } }  fragment progressFragment on Progress { finished inLibrary progress isPublic }  fragment progressTextBookFragment on TextBook { pr" +
            "ogress { __typename ...progressFragment } }  fragment snippetTextBookFragment on TextBook { __typename book { __typename ...snippetBookFragment } availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } ...progressTextBookFragment }  fragment availabilityFragment on Availability { ageRestriction { name value } state { __typename ... on Available { accessInfo { type } expiredAt availableUntilWithGracePeriod } ... on Unavailable { reason } } }  fragment availabilitySnippetTextBookFragment on TextBook { __typename ...snippetTextBookFragment availability { __typename ...availabilityFragment } }  fragment textSerialFragment on TextSerial { availability { __typename ...ageRestrictionFragment } book { __typename ...bookFragment } }  fragment episodesTextSerialFragment on TextSerial { episodes { total } }  fragment snippetTextSerialFragment on TextSerial { __typename book {" +
            " __typename ...snippetBookFragment } availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } ...textSerialFragment ...episodesTextSerialFragment }  fragment availabilitySnippetTextSerialFragment on TextSerial { __typename ...snippetTextSerialFragment availability { __typename ...availabilityFragment } }  fragment narratorsAudioBookFragment on AudioBook { narrators { __typename ...personNameFragment } }  fragment progressAudioBookFragment on AudioBook { progress { __typename ...progressFragment } }  fragment snippetAudioBookFragment on AudioBook { __typename book { __typename ...snippetBookFragment } ...narratorsAudioBookFragment ...progressAudioBookFragment availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } }  fragment availabilitySnippetAudioBookFragment on AudioBook { __typename ...snippetAudioBookFragment availability { __typename ..." +
            "availabilityFragment } }  fragment progressComicBookFragment on ComicBook { progress { __typename ...progressFragment } }  fragment snippetComicBookFragment on ComicBook { __typename book { __typename ...snippetBookFragment } ...progressComicBookFragment availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } }  fragment availabilitySnippetComicBookFragment on ComicBook { __typename ...snippetComicBookFragment availability { __typename ...availabilityFragment } }  fragment seriesItemFragment on SeriesItemWithPosition { item { __typename ...availabilitySnippetTextBookFragment ...availabilitySnippetTextSerialFragment ...availabilitySnippetAudioBookFragment ...availabilitySnippetComicBookFragment } position }";

    public static final String PERSON_V2 =
            "query PersonV2($uuid: ID!, $cursor: String!, $step: Int!, $includePerson: Boolean!, $includeAuthorRelations: Boolean!, $includeIllustratorRelations: Boolean!, $includeNarratorRelations: Boolean!, $includeTranslatorRelations: Boolean!, $includeBookRelations: Boolean!, $includeAudiobookRelations: Boolean!, $includeComicbookRelations: Boolean!) { person(uuid: $uuid) { __typename ...fullPersonFragment @include(if: $includePerson) relations { author @include(if: $includeAuthorRelations) { books(cursor: $cursor, step: $step) @include(if: $includeBookRelations) { __typename ...textbookItemsFragment } audiobooks(cursor: $cursor, step: $step) @include(if: $includeAudiobookRelations) { __typename ...audiobookItemsFragment } comicbooks(cursor: $cursor, step: $step) @include(if: $includeComicbookRelations) { __typename ...comicbookItemsFragment } } illustrator @include(if: $includeIllustratorRelatio" +
            "ns) { books(cursor: $cursor, step: $step) @include(if: $includeBookRelations) { __typename ...textbookItemsFragment } comicbooks(cursor: $cursor, step: $step) @include(if: $includeComicbookRelations) { __typename ...comicbookItemsFragment } } narrator(cursor: $cursor, step: $step) @include(if: $includeNarratorRelations) { __typename ...audiobookItemsFragment } translator @include(if: $includeTranslatorRelations) { books(cursor: $cursor, step: $step) @include(if: $includeBookRelations) { __typename ...textbookItemsFragment } audiobooks(cursor: $cursor, step: $step) @include(if: $includeAudiobookRelations) { __typename ...audiobookItemsFragment } comicbooks(cursor: $cursor, step: $step) @include(if: $includeComicbookRelations) { __typename ...comicbookItemsFragment } } } } }  fragment coverFragment on Cover { url ratio backgroundColorHex }  fragment incompleteDateFragment on IncompleteDate" +
            " { day month year }  fragment externalLinkFragment on ExternalLink { categories cover { __typename ...coverFragment } description title url uuid }  fragment subscriptionPersonFragment on Person { subscription { muted } }  fragment personNameFragment on Person { name uuid }  fragment bookFragment on Book { name cover { __typename ...coverFragment } uuid initUuid authors { __typename ...personNameFragment } }  fragment subscriptionLevelsFragment on Book { subscriptionLevels }  fragment snippetBookFragment on Book { __typename ...bookFragment ...subscriptionLevelsFragment auditory { total } }  fragment narratorsAudioBookFragment on AudioBook { narrators { __typename ...personNameFragment } }  fragment progressFragment on Progress { finished inLibrary progress isPublic }  fragment progressAudioBookFragment on AudioBook { progress { __typename ...progressFragment } }  fragment subscriptionsFr" +
            "agment on Availability { subscriptions { types } }  fragment ageRestrictionFragment on Availability { ageRestriction { name value } }  fragment snippetAudioBookFragment on AudioBook { __typename book { __typename ...snippetBookFragment } ...narratorsAudioBookFragment ...progressAudioBookFragment availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } }  fragment availabilityFragment on Availability { ageRestriction { name value } state { __typename ... on Available { accessInfo { type } expiredAt availableUntilWithGracePeriod } ... on Unavailable { reason } } }  fragment availabilitySnippetAudioBookFragment on AudioBook { __typename ...snippetAudioBookFragment availability { __typename ...availabilityFragment } }  fragment progressTextBookFragment on TextBook { progress { __typename ...progressFragment } }  fragment snippetTextBookFragment on TextBook { __typename " +
            "book { __typename ...snippetBookFragment } availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } ...progressTextBookFragment }  fragment availabilitySnippetTextBookFragment on TextBook { __typename ...snippetTextBookFragment availability { __typename ...availabilityFragment } }  fragment progressComicBookFragment on ComicBook { progress { __typename ...progressFragment } }  fragment snippetComicBookFragment on ComicBook { __typename book { __typename ...snippetBookFragment } ...progressComicBookFragment availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } }  fragment availabilitySnippetComicBookFragment on ComicBook { __typename ...snippetComicBookFragment availability { __typename ...availabilityFragment } }  fragment fullPersonFragment on Person { __typename author { totalBook } avatar { __typename ...coverFragment } bornAt { __typenam" +
            "e ...incompleteDateFragment } diedAt { __typename ...incompleteDateFragment } gender name about hidden narrator { totalBook } roles translator { totalBook } uuid worksCount externalLinks { __typename ...externalLinkFragment } ...subscriptionPersonFragment featuredWork { __typename ...availabilitySnippetAudioBookFragment ...availabilitySnippetTextBookFragment ...availabilitySnippetComicBookFragment } }  fragment textSerialFragment on TextSerial { availability { __typename ...ageRestrictionFragment } book { __typename ...bookFragment } }  fragment episodesTextSerialFragment on TextSerial { episodes { total } }  fragment snippetTextSerialFragment on TextSerial { __typename book { __typename ...snippetBookFragment } availability { __typename ...subscriptionsFragment ...ageRestrictionFragment } ...textSerialFragment ...episodesTextSerialFragment }  fragment availabilitySnippetTextSerialFragme" +
            "nt on TextSerial { __typename ...snippetTextSerialFragment availability { __typename ...availabilityFragment } }  fragment textbookItemsFragment on TextbookItems { cursor page { __typename ...availabilitySnippetTextBookFragment ...availabilitySnippetTextSerialFragment } }  fragment audiobookItemsFragment on AudiobookItems { cursor page { __typename ...availabilitySnippetAudioBookFragment } }  fragment comicbookItemsFragment on ComicbookItems { cursor page { __typename ...availabilitySnippetComicBookFragment } }";

    public static JSONObject buildProgressUpdatedBody(JSONArray textbookProgresses) throws JSONException {
        JSONObject vars = new JSONObject();
        vars.put("textbookProgresses", textbookProgresses != null ? textbookProgresses : new JSONArray());
        vars.put("textSerialProgresses", new JSONArray());
        vars.put("audiobookProgresses", new JSONArray());
        vars.put("comicbookProgresses", new JSONArray());
        JSONObject body = new JSONObject();
        body.put("operationName", "ProgressUpdated");
        body.put("query", PROGRESS_UPDATED);
        body.put("variables", vars);
        return body;
    }

    public static JSONObject buildGetContentsFromTimestampBody(String cursor, String fromTsIso) throws JSONException {
        JSONObject q = new JSONObject();
        q.put("cursor", cursor != null ? cursor : "");
        q.put("fromTs", (fromTsIso != null && !fromTsIso.trim().isEmpty()) ? fromTsIso.trim() : "1970-01-01T00:00:00.000Z");
        JSONObject vars = new JSONObject();
        vars.put("query", q);
        JSONObject body = new JSONObject();
        body.put("operationName", "GetContentsFromTimestamp");
        body.put("query", GET_CONTENTS_FROM_TIMESTAMP);
        body.put("variables", vars);
        return body;
    }

    public static JSONObject buildTextBookCurrentProgressBody(String bookUuid) throws JSONException {
        JSONObject vars = new JSONObject();
        vars.put("uuid", bookUuid);
        JSONObject body = new JSONObject();
        body.put("operationName", "TextBookCurrentProgress");
        body.put("query", TEXT_BOOK_CURRENT_PROGRESS);
        body.put("variables", vars);
        return body;
    }

    public static JSONObject buildUserLibraryCardsBody(String cursor, String statusFilter, String sortMode, int limit) throws JSONException {
        JSONObject filters = new JSONObject();
        filters.put("advancedFilters", new JSONArray());
        JSONArray types = new JSONArray();
        types.put("TEXT");
        filters.put("contentTypeFilters", types);
        if (statusFilter != null && !statusFilter.trim().isEmpty()) {
            filters.put("statusFilter", statusFilter.trim());
        } else {
            filters.put("statusFilter", JSONObject.NULL);
        }
        JSONObject params = new JSONObject();
        params.put("cursor", cursor != null ? cursor : "");
        params.put("paginationSessionId", "");
        params.put("limit", limit > 0 ? limit : 20);
        params.put("sort", "ADDED_AT".equals(sortMode) ? "ADDED_AT" : "UPDATED_AT");
        params.put("filters", filters);

        JSONObject vars = new JSONObject();
        vars.put("params", params);
        JSONObject body = new JSONObject();
        body.put("operationName", "UserLibraryCards");
        body.put("query", USER_LIBRARY_CARDS);
        body.put("variables", vars);
        return body;
    }

    public static JSONObject buildUserLibraryBody(String login, String cursor, String state, int step) throws JSONException {
        JSONObject params = new JSONObject();
        params.put("cursor", cursor != null ? cursor : "");
        params.put("state", (state != null && !state.trim().isEmpty()) ? state.trim() : "ALL");
        params.put("step", step > 0 ? step : 50);

        JSONObject vars = new JSONObject();
        vars.put("login", login != null ? login : "");
        vars.put("params", params);
        JSONObject body = new JSONObject();
        body.put("operationName", "UserLibrary");
        body.put("query", USER_LIBRARY);
        body.put("variables", vars);
        return body;
    }

    public static JSONObject buildProfileSubsCountBody() throws JSONException {
        JSONObject body = new JSONObject();
        body.put("operationName", "ProfileSubsCountAgeRestriction");
        body.put("query", PROFILE_SUBS_COUNT_AGE_RESTRICTION);
        body.put("variables", new JSONObject());
        return body;
    }

    public static JSONObject buildProfileSubscriptionsBody(String cursor, int perPage) throws JSONException {
        JSONArray sources = new JSONArray();
        sources.put("SUBSCRIPTION_FILTER_SOURCE_PERSON");
        JSONObject subParams = new JSONObject();
        subParams.put("cursor", cursor != null ? cursor : "");
        subParams.put("perPage", perPage > 0 ? perPage : 30);
        subParams.put("subscriptionFilterSource", sources);
        JSONObject vars = new JSONObject();
        vars.put("subscriptionParams", subParams);
        JSONObject body = new JSONObject();
        body.put("operationName", "ProfileSubscriptions");
        body.put("query", PROFILE_SUBSCRIPTIONS);
        body.put("variables", vars);
        return body;
    }

    public static JSONObject buildSourceSubscriptionBody(boolean subscribe, String source, String uuid) throws JSONException {
        JSONObject vars = new JSONObject();
        vars.put("source", source);
        vars.put("uuid", uuid);
        JSONObject body = new JSONObject();
        body.put("operationName", subscribe ? "SubscribeOnSource" : "UnsubscribeFromSource");
        body.put("query", subscribe ? SUBSCRIBE_ON_SOURCE : UNSUBSCRIBE_FROM_SOURCE);
        body.put("variables", vars);
        return body;
    }

    public static JSONObject buildSeriesPartsBody(String seriesUuid, String cursor, int step) throws JSONException {
        JSONObject params = new JSONObject();
        params.put("cursor", cursor != null ? cursor : "");
        params.put("order", "ASCENDING");
        params.put("step", step > 0 ? step : 50);
        JSONObject vars = new JSONObject();
        vars.put("uuid", seriesUuid);
        vars.put("params", params);
        JSONObject body = new JSONObject();
        body.put("operationName", "SeriesParts");
        body.put("query", SERIES_PARTS);
        body.put("variables", vars);
        return body;
    }

    public static JSONObject buildPersonV2Body(String personUuid, String cursor, int step) throws JSONException {
        JSONObject vars = new JSONObject();
        vars.put("uuid", personUuid);
        vars.put("cursor", cursor != null ? cursor : "");
        vars.put("step", step > 0 ? step : 30);
        vars.put("includePerson", true);
        vars.put("includeAuthorRelations", true);
        vars.put("includeIllustratorRelations", false);
        vars.put("includeNarratorRelations", false);
        vars.put("includeTranslatorRelations", false);
        vars.put("includeBookRelations", true);
        vars.put("includeAudiobookRelations", false);
        vars.put("includeComicbookRelations", false);
        JSONObject body = new JSONObject();
        body.put("operationName", "PersonV2");
        body.put("query", PERSON_V2);
        body.put("variables", vars);
        return body;
    }
}
