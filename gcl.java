///usr/bin/env jbang "$0" "$@" ; exit $?

//JAVA 25+

//DEPS com.h2database:h2-mvstore:2.5.252
//DEPS org.eclipse.jgit:org.eclipse.jgit:8.0.0.202612020050-r
//DEPS org.kohsuke:github-api:2.0-rc.7
//DEPS info.picocli:picocli:4.7.7
//DEPS one.util:streamex:0.9.0
//DEPS me.tongfei:progressbar:0.10.2
//DEPS org.jline:jline-terminal:4.7.1
//DEPS org.eclipse.collections:eclipse-collections:13.0.0

//DEPS org.tinylog:tinylog-api:2.8.1
//DEPS org.tinylog:tinylog-impl:2.8.1
//DEPS org.tinylog:slf4j-tinylog:2.8.1 // because of jgit
//FILES tinylog.properties

import java.io.Console;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import me.tongfei.progressbar.ProgressBar;
import one.util.streamex.StreamEx;
import org.eclipse.collections.api.multimap.MutableMultimap;
import org.eclipse.collections.impl.factory.Multimaps;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevSort;
import org.eclipse.jgit.revwalk.RevWalk;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.kohsuke.github.GHCommit;
import org.kohsuke.github.GHException;
import org.kohsuke.github.GHFileNotFoundException;
import org.kohsuke.github.GHPullRequest;
import org.kohsuke.github.GHPullRequestCommitDetail;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GHUser;
import org.kohsuke.github.GitHub;
import org.kohsuke.github.PagedIterator;
import org.kohsuke.github.PagedSearchIterable;
import org.tinylog.Logger;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

@Command(name = "gcl",
        version = "gcl 2025-10-30",
        mixinStandardHelpOptions = true,
        sortSynopsis = false)
public class gcl implements Callable<Integer> {

    private static boolean hasStartRevision;
    private static boolean hasEndRevision;
    private static boolean hasRepository;

    private static final Pattern numberAtEnd = Pattern.compile(".*\\(#(\\d+)\\)$");
    private static final Pattern mergeCommit = Pattern.compile("^Merge pull request #(\\d+) from.*");
    private final String NO_PR = "(none)";

    @Parameters(index = "0", arity = "0..1", description = "The path to the git repository to analyse.")
    private Path repositoryPath = Path.of(".");

    @Option(names = "--startrevision", description = "The first revision to check (tag or commit id). Excluded.")
    private String startCommitRevStr;

    @Option(names = "--endrevision", description = "The last revision to check (tag or commit id). Included.")
    private String endCommitRevStr;

    @Option(names = "--repository", description = "The GitHub repository in the form owner/repository. E.g., JabRef/jabref")
    private String ownerRepository;

    @Option(names = "--cols", description = "Number of columns")
    private Integer cols = 6;

    @Option(names = "--filter", split = ",")
    private List<String> ignoredUsers = List.of(
            "allcontributors[bot]",
            "dependabot[bot]",
            "dependabot",
            "apps/dependabot",
            "apps/githubactions",
            "Copilot",
            "cursoragent",
            "Github-Action-Bot",
            "gradle-update-robot",
            "junie-agent",
            "renovate[bot]",
            "renovate-bot");

    @Option(names = "--filter-emails", split = ",")
    private List<String> ignoredEmails = List.of(
            "49699333+dependabot[bot]@users.noreply.github.com",
            "bot@renovateapp.com",
            "cursoragent@cursor.com",
            "junie@jetbrains.com",
            "noreply@anthropic.com",
            "renovate@whitesourcesoftware.com",
            "118344674+github-merge-queue@users.noreply.github.com",
            "github-merge-queue@users.noreply.github.com",
            "gradle-update-robot@regolo.cc",
            "team@moderne.io");

    @Option(names = {"-l", "--github-lookup"}, description = "Should calls be made to GitHub's API for user information", negatable = true)
    boolean ghLookup = true;

    @Option(names = {"-m", "--login-mapping"}, description = {"Mapping of GitHub logins to names. Format: name=login"})
    Map<String, String> loginMapping = Map.of("shawn.jj", "shawn-jj",
            "Harshit.Gupta7", "harsh1898",
            "Ramandeep Singh", "rdsingh13",
            "luklehnert", "lwlR",
            "Filippa Nilsson", "filippanilsson",
            "Houssem Nasri", "HoussemNasri",
            "Anish.Pal", "pal-anish");

    private static final String avatarImgWidth = "117";

    private static final String githubUsersEmailSuffix = "@users.noreply.github.com";

    /// Matches both `login@users.noreply.github.com` and `12345+login@users.noreply.github.com`
    private static final Pattern githubUsersEmail = Pattern.compile("(?:\\d+\\+)?([^@+]+)" + Pattern.quote(githubUsersEmailSuffix), Pattern.CASE_INSENSITIVE);

    private static final String coAuthoredByPrefix = "Co-authored-by:";

    /// Number of commits to inspect when searching for the GitHub account belonging to an email
    private static final int maxCommitsToInspect = 10;

    private record Contributor(String name, String url, String avatarUrl, String commitName) implements Serializable {
        public String getUserId() {
            // Example: https://github.com/LoayGhreeb, then userId is LoeyGhreeb
            return url.substring(url.lastIndexOf('/') + 1);
        }
    }

    private record CoAuthor(String name, String email) {
        /// Expected formats:
        /// "Co-authored-by: Name <email>"
        /// "Co-authored-by: Name <email"     // missing '>'
        /// "Co-authored-by: Name"            // no email
        /// Any case/spacing variations are tolerated.
        public CoAuthor(String line) {
            Logger.trace("Parsing \"{}\"...", line);

            final String prefix = "co-authored-by:";
            final String raw    = line == null ? "" : line.trim();
            final String lower  = raw.toLowerCase(Locale.ROOT);

            int prefPos = lower.indexOf(prefix);
            int start   = (prefPos >= 0) ? prefPos + prefix.length() : 0;
            String rest = raw.substring(Math.min(start, raw.length())).trim();

            int lt = rest.indexOf('<');
            if (lt < 0) {
                Logger.warn("No < found in Co-authored-by line {}", line);
            }
            int gt = (lt >= 0) ? rest.indexOf('>', lt + 1) : -1;
            if (gt < 0) {
                Logger.warn("No > found in Co-authored-by line {}", line);
            }

            String name  = (lt >= 0 ? rest.substring(0, lt) : rest).trim();
            String email = (lt >= 0
                ? rest.substring(lt + 1, (gt >= 0 ? gt : rest.length()))
                : "").trim();

            this(name, email);

            Logger.trace("Parsed \"{}\" into {}", line, this);
        }
    }

    private SortedSet<Contributor> contributors = new TreeSet<>(
            Comparator.comparing(Contributor::name, String.CASE_INSENSITIVE_ORDER)
                      // Different persons can have the same name
                      .thenComparing(Contributor::url));

    private SortedSet<String> fallbacks = new TreeSet<>();

    private Set<CoAuthor> alreadyChecked = new HashSet<>();

    private record PRAppearance(String prNumber, String sha) {
    }

    private MutableMultimap<String, PRAppearance> fallbackSources = Multimaps.mutable.sortedBag.empty(Comparator.comparing(PRAppearance::prNumber));

    public static void main(String... args) throws Exception {
        useUtf8IfRedirected();

        CommandLine commandLine = new CommandLine(new gcl());

        CommandLine.ParseResult parseResult = commandLine.parseArgs(args);
        hasStartRevision = parseResult.hasMatchedOption("--startrevision");
        hasEndRevision = parseResult.hasMatchedOption("--endrevision");
        hasRepository = parseResult.hasMatchedOption("--repository");

        int exitCode = commandLine.execute(args);
        System.exit(exitCode);
    }

    /**
     * On Windows, Java writes redirected output in the system encoding (e.g., windows-1252), which breaks names in the generated Markdown.
     * A terminal expects its own encoding; thus, the output is kept as is there.
     */
    private static void useUtf8IfRedirected() {
        Console console = System.console();
        if (console == null || !console.isTerminal()) {
            System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8));
        }
    }

    @Override
    public Integer call() throws Exception {
        Logger.info("Opening local git repository {}...", repositoryPath);

        if (!Files.exists(repositoryPath)) {
            Logger.error("Path {} not found", repositoryPath);
            return 1;
        }

        try (MVStore store = new MVStore.Builder().
                fileName("gcl.mv").
                open();
             Git git = Git.open(repositoryPath.toFile());
             Repository repository = git.getRepository()) {

            String remoteOriginUrl = "n/a";
            if (!hasRepository) {
                // Source: https://stackoverflow.com/a/38062680/873282
                remoteOriginUrl = git.getRepository().getConfig().getString("remote", "origin", "url");
                if (remoteOriginUrl.startsWith("git@")) {
                    ownerRepository = remoteOriginUrl.substring(remoteOriginUrl.indexOf(':') + 1, remoteOriginUrl.lastIndexOf('.'));
                } else {
                    ownerRepository = remoteOriginUrl.substring(remoteOriginUrl.indexOf("github.com/") + "github.com/".length());
                    if (ownerRepository.endsWith(".git")) {
                        ownerRepository = ownerRepository.substring(0, ownerRepository.length() - ".git".length());
                    }
                }
            }

            Logger.info("Connecting to {}...", ownerRepository);
            GitHub gitHub = GitHub.connect();

            GHRepository gitHubRepository;
            try {
                gitHubRepository = gitHub.getRepository(ownerRepository);
            } catch (IllegalArgumentException e) {
                Logger.error("Error in repository reference {}", ownerRepository);
                if (!hasRepository) {
                    Logger.error("It was automatically derived from {}", remoteOriginUrl);
                }
                return 1;
            }

            CommitRangeInformation commitRangeInformation = getCommitRangeInformation(repository, git);
            MVMap<String, Contributor> loginToContributor = store.openMap("loginToContributor");
            // "v2", because the first version contains accounts guessed by name
            MVMap<String, Contributor> emailToContributor = store.openMap("emailToContributor-v2");

            // We need a completely new RevWalk object to have RevSort.REVERSE working
            // MWE shown at https://stackoverflow.com/a/78390567/873282.
            try (RevWalk revWalk = new RevWalk(repository);
                 ProgressBar progressBar = new ProgressBar("Analyzing", (int) commitRangeInformation.days())) {
                revWalk.markUninteresting(revWalk.parseCommit(repository.resolve(commitRangeInformation.startCommitId())));
                revWalk.markStart(revWalk.parseCommit(repository.resolve(commitRangeInformation.endCommitId())));
                revWalk.sort(RevSort.REVERSE);
                Iterator<RevCommit> commitIterator = revWalk.iterator();
                while (commitIterator.hasNext()) {
                    RevCommit commit = commitIterator.next();
                    analyzeCommit(progressBar, gitHub, gitHubRepository, loginToContributor, emailToContributor, commitRangeInformation.startDate(), commit);
                }
            }
        }

        Logger.debug("Found contributors {}", contributors);
        Logger.debug("Used fallbacks {}", fallbacks);
        Logger.debug("Fallback source {}", fallbackSources);

        if (!fallbacks.isEmpty()) {
            outputFallbacks();
        }

        System.out.println();

        printMarkdownSnippet();

        return 0;
    }

    private CommitRangeInformation getCommitRangeInformation(Repository repository, Git git) throws IOException, GitAPIException {
        RevCommit startCommit;
        RevCommit endCommit;
        Instant startDate;
        long days;
        try (RevWalk revWalk = new RevWalk(repository)) {
            if (hasStartRevision) {
                startCommit = revWalk.parseCommit(repository.resolve(startCommitRevStr));
            } else {
                RevCommit root = revWalk.parseCommit(repository.resolve(Constants.HEAD));
                revWalk.sort(RevSort.REVERSE);
                revWalk.markStart(root);
                startCommit = revWalk.next();
                Logger.trace("No explicit start commit, using {}", startCommit.getId().name());
            }

            if (hasEndRevision) {
                endCommit = revWalk.parseCommit(repository.resolve(endCommitRevStr));
            } else {
                // Hint by https://stackoverflow.com/a/59274329/873282
                endCommit = git.log().setMaxCount(1).call().iterator().next();
                Logger.trace("No explicit end commit, using {}", endCommit.getId().name());
            }

            startDate = startCommit.getAuthorIdent().getWhen().toInstant();
            Instant endDate = endCommit.getAuthorIdent().getWhen().toInstant();

            if (startDate.isAfter(endDate)) {
                Logger.warn("Start date is after end date. Swapping.");
                // Swap start and end date
                Instant tmp = endDate;
                endDate = startDate;
                startDate = tmp;
            }

            days = Duration.between(startDate, endDate).toDays();

            DateTimeFormatter isoDateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneId.systemDefault());
            Logger.info("Analyzing {} days: From {} to {}",
                    days,
                    isoDateTimeFormatter.format(startDate),
                    isoDateTimeFormatter.format(endDate));

        }

        return new CommitRangeInformation(startCommit.name(), startDate, days, endCommit.name());
    }

    private record CommitRangeInformation(String startCommitId, Instant startDate, long days, String endCommitId) {
    }

    private void outputFallbacks() {
        System.out.println();
        System.out.println("Fallbacks:");
        System.out.println();

        Integer maxLength = fallbacks.stream().map(String::length).max(Integer::compareTo).get();
        fallbacks.stream().forEach(fallback -> {
            String fallbackFormatted = String.format("%-" + maxLength + "s", fallback);
            fallbackSources.get(fallback).stream().forEach(pr -> {
                if (pr.prNumber.equals(NO_PR)) {
                    System.out.println(fallbackFormatted
                            + " https://github.com/%s/commit/%s".formatted(ownerRepository, pr.sha));
                } else {
                    System.out.println(fallbackFormatted
                            + " https://github.com/%s/pull/%s".formatted(ownerRepository, pr.prNumber)
                            + " https://github.com/%s/pull/%s/commits/%s".formatted(ownerRepository, pr.prNumber, pr.sha)
                    );
                }
            });
        });
    }

    /**
     * Analyzes a commit found in the repository. Will then diverge to the pull request analysis if a PR number is found in the commit message. Otherwise, the commit is analyzed as a regular commit.
     *
     * @param progressBar the progress bar - required display the progress of the analysis
     */
    private void analyzeCommit(ProgressBar progressBar, GitHub gitHub, GHRepository ghRepository, MVMap<String, Contributor> loginToContributor, MVMap<String, Contributor> emailToContributor, Instant startDate, RevCommit commit) throws IOException {
        long daysSinceFirstCommit = Duration.between(startDate, commit.getAuthorIdent().getWhen().toInstant()).toDays();
        Logger.trace("{} daysSinceFirstCommit", daysSinceFirstCommit);

        progressBar.stepTo(Math.max((int) daysSinceFirstCommit, progressBar.getCurrent()));

        String shortMessage = commit.getShortMessage();
        Logger.trace("Checking commit \"{}\" ({})", shortMessage, commit.getId().name());

        Matcher matcher = numberAtEnd.matcher(shortMessage);
        String prNumber = null;
        if (matcher.matches()) {
            prNumber = matcher.group(1);
        }
        if (prNumber == null) {
            matcher = mergeCommit.matcher(shortMessage);
            if (matcher.matches()) {
                prNumber = matcher.group(1);
            }
        }
        if (prNumber == null) {
            Logger.trace("No PR number found in commit message");
            addContributorFromRevCommit(commit, emailToContributor, gitHub, ghRepository);
        } else {
            if (!analyzePullRequest(progressBar, ghRepository, loginToContributor, emailToContributor, gitHub, prNumber, commit.getName())) {
                Logger.trace("PR was 404. Interpreting commit itself");
                addContributorFromRevCommit(commit, emailToContributor, gitHub, ghRepository);
            }
        }
    }

    private void addContributorFromRevCommit(RevCommit commit, MVMap<String, Contributor> emailToContributor, GitHub gitHub, GHRepository ghRepository) {
        CoAuthor authorOfCommit = new CoAuthor(commit.getAuthorIdent().getName(), commit.getAuthorIdent().getEmailAddress());
        GHCommit commit1 = null;
        try {
             commit1 = ghRepository.getCommit(commit.getName());
        } catch (IOException e) {
            Logger.error("Could not get commit {} from GitHub", commit.getName(), e);
        }

        if ((commit1 != null)) {
            try {
                GHUser author = commit1.getAuthor();
                if (author == null) {
                    Logger.debug("GitHub did not provide author for {} ({})", commit.getName(), commit.getAuthorIdent().toExternalString());
                } else {
                    String name = author.getName();
                    if (name == null) {
                        name = author.getLogin();
                    }

                    Contributor contributor = new Contributor(name, author.getHtmlUrl().toString(), author.getAvatarUrl(), commit.getName());

                    boolean ignored = false;

                    String email = author.getEmail();
                    if (email != null && ignoredEmails.contains(email)) {
                        Logger.trace("Ignored because of email: {}", contributor);
                        ignored = true;
                    }

                    if (name != null && isIgnoredUser(name)) {
                        Logger.trace("Ignored because of name: {}", contributor);
                        ignored = true;
                    }

                    if (author.getLogin() != null && isIgnoredUser(author.getLogin())) {
                        Logger.trace("Ignored because of login: {}", contributor);
                        ignored = true;
                    }

                    if (!ignored) {
                        emailToContributor.put(commit.getAuthorIdent().getEmailAddress(), contributor);
                        addContributor(contributor);
                    }
                }
            } catch (IOException e) {
                Logger.error("Could not get login information from commit {} from GitHub", commit.getName(), e);
            }
        }

        analyzeRegularCommit(authorOfCommit, emailToContributor, gitHub, ghRepository, NO_PR, commit.getName(), commit.getFullMessage());
    }

    /**
     * Checks for a login or name. GitHub reserves the suffix "[bot]" for apps, thus these are always ignored.
     */
    private boolean isIgnoredUser(String user) {
        return user != null
                && (user.endsWith("[bot]") || ignoredUsers.stream().anyMatch(user::equalsIgnoreCase));
    }

    /**
     * @implNote Separate method to allow for easier debugging for addition of contributors
     */
    private boolean addContributor(Contributor contributor) {
        Logger.trace("Adding {} to {]", contributor, contributors);
        return contributors.add(contributor);
    }

    /**
     * @param number the PR number
     * @return false if the PR did not exist
     */
    private boolean analyzePullRequest(ProgressBar progressBar, GHRepository ghRepository, MVMap<String, Contributor> loginToContributor, MVMap<String, Contributor> emailToContributor, GitHub gitHub, String number, String prCommitNumber) throws IOException {
        Logger.trace("Investigating PR #{}", number);
        progressBar.setExtraMessage("PR " + number);
        int prNumber = Integer.parseInt(number);
        GHPullRequest pullRequest;
        try {
            pullRequest = ghRepository.getPullRequest(prNumber);
        } catch (GHFileNotFoundException e) {
            Logger.warn("Pull request #{} not found. Referenced from commit {}.", prNumber, prCommitNumber);
            return false;
        }
        GHUser user = pullRequest.getUser();
        storeContributorData(loginToContributor, emailToContributor, user, prCommitNumber);

        PagedIterator<GHPullRequestCommitDetail> ghCommitIterator = pullRequest.listCommits().iterator();
        while (ghCommitIterator.hasNext()) {
            GHPullRequestCommitDetail ghCommit = ghCommitIterator.next();
            analyzeGhCommit(emailToContributor, gitHub, ghRepository, number, ghCommit);
        }

        return true;
    }

    private void analyzeGhCommit(MVMap<String, Contributor> emailToContributor, GitHub gitHub, GHRepository ghRepository, String number, GHPullRequestCommitDetail ghCommit) {
        GHPullRequestCommitDetail.Commit theCommit = ghCommit.getCommit();

        // GHPullRequestCommitDetail does not offer the GitHub account of the author.
        // Therefore, analyzeRegularCommit fetches the commit itself if the email is not yet known.
        CoAuthor authorOfCommit = new CoAuthor(theCommit.getAuthor().getName(), theCommit.getAuthor().getEmail());
        analyzeRegularCommit(authorOfCommit, emailToContributor, gitHub, ghRepository, number, ghCommit.getSha(), theCommit.getMessage());
    }

    private void analyzeRegularCommit(CoAuthor authorOfCommit, MVMap<String, Contributor> emailToContributor, GitHub gitHub, GHRepository ghRepository, String prNumber, String commitName, String commitMessage) {
        Optional<Contributor> contributor = lookupContributorData(emailToContributor, gitHub, prNumber, commitName, authorOfCommit, () -> getLinkedAuthor(ghRepository, commitName));
        // In case an author is ignored, the Optional is empty
        contributor.ifPresent(contributors::add);

        // Parse commit message for "Co-authored-by" hints
        commitMessage.lines()
                     .filter(line -> line.regionMatches(true, 0, coAuthoredByPrefix, 0, coAuthoredByPrefix.length()))
                     .map(CoAuthor::new)
                     .map(coAuthor -> lookupContributorData(emailToContributor, gitHub, prNumber, commitName, coAuthor, () -> null))
                     .filter(Optional::isPresent)
                     .map(Optional::get)
                     .forEach(contributors::add);
    }

    /**
     * Converts contributors to a markdown table.
     */
    private void printMarkdownSnippet() {
        String heading = "|" + "  |".repeat(cols);
        System.out.println(heading);

        String headingSeparator = "|" + " --  |".repeat(cols);
        System.out.println(headingSeparator);

        StreamEx.ofSubLists(cleanUpContributors(contributors), cols)
                .forEach(subList -> {
                    boolean isShorterList = subList.size() < cols;

                    // first line
                    List<String> elements = subList.stream()
                                                   .map(contributor -> getFormattedFirstLineEntry(contributor))
                                                   .toList();

                    String suffix = "";
                    if (isShorterList) {
                        suffix = "  |".repeat(cols - subList.size());
                    }

                    System.out.println(elements.stream()
                                               .collect(Collectors.joining(" | ", "| ", " |")) + suffix);

                    // second line
                    System.out.println(subList.stream()
                                              .map(contributor -> getFormattedSecondLineEntry(contributor))
                                              .collect(Collectors.joining(" | ", "| ", " |")) + suffix);
                });
    }

    private List<Contributor> cleanUpContributors(SortedSet<Contributor> contributors) {
        LinkedHashMap<String, Contributor> urlToContributor = new LinkedHashMap<>();
        Set<String> namesWithAccount = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        contributors.stream().filter(contributor -> !contributor.url().isEmpty()).map(Contributor::name).forEach(namesWithAccount::add);
        contributors.forEach(contributor -> {
            if (contributor.url().isEmpty()) {
                // No GitHub account found. The URL cannot be used as key, because it is the same for all of them.
                if (!namesWithAccount.contains(contributor.name())) {
                    urlToContributor.put("name:" + contributor.name(), contributor);
                }
                return;
            }
            String userId = contributor.getUserId();
            if (isIgnoredUser(userId)) {
                Logger.trace("Ignored because of userId {}: {}", userId, contributor);
                return;
            }
            if (urlToContributor.containsKey(contributor.url())) {
                Logger.trace("Duplicate URL found: {}", contributor.url());
                Contributor existingContributor = urlToContributor.get(contributor.url());
                if (!existingContributor.name().contains(" ")) {
                    // Heuristics: Names without space are not real names (but rather login names)
                    Logger.trace("Replacing {} with {}", existingContributor, contributor);
                    urlToContributor.put(contributor.url(), contributor);
                }
            } else {
                urlToContributor.put(contributor.url(), contributor);
            }
        });
        return urlToContributor.values().stream().toList();
    }

    private static String getFormattedFirstLineEntry(Contributor contributor) {
        if (contributor.url().isEmpty()) {
            return contributor.name();
        }
        return """
               [<img alt="%s" src="%s&w=%4$s" width="%4$s">](%3$s)""".formatted(contributor.name(), contributor.avatarUrl(), contributor.url(), avatarImgWidth);
    }

    private static String getFormattedSecondLineEntry(Contributor contributor) {
        if (contributor.url().isEmpty()) {
            return "";
        }
        return """
               [%s](%s)""".formatted(contributor.name(), contributor.url());
    }

    /**
     * Derives the contributor based on given ghUser and adds it to the loginToContributor and emailToContributor maps as well as to the contributors set.
     */
    private void storeContributorData(MVMap<String, Contributor> loginToContributor, MVMap<String, Contributor> emailToContributor, GHUser ghUser, String prCommitNumber) {
        Logger.trace("Handling {}", ghUser);
        String login = ghUser.getLogin();
        Logger.trace("Login: {}", login);

        if (isIgnoredUser(login)) {
            Logger.trace("Ignored because of login {}", login);
            return;
        } else {
            Logger.trace("Not ignored because of login {}", login);
        }

        Contributor contributor = loginToContributor.get(login);
        Logger.trace("Found contributor {}", contributor);
        if (contributor != null) {
            addContributor(contributor);
            putIntoEmailToContributorMap(emailToContributor, ghUser, contributor);
            return;
        }

        String name;
        try {
            name = ghUser.getName();
        } catch (IOException e) {
            name = login;
        }
        if (name == null) {
            Logger.debug("Could not get name for {}. Falling back to login.", ghUser, login);
            name = login;
        }

        if (isIgnoredUser(name)) {
            Logger.trace("Ignored because of name {}", name);
            return;
        }

        Contributor newContributor = new Contributor(name, ghUser.getHtmlUrl().toString(), ghUser.getAvatarUrl(), prCommitNumber);
        Logger.trace("Created new contributor {} based on PR data", newContributor);
        loginToContributor.put(login, newContributor);
        addContributor(newContributor);

        putIntoEmailToContributorMap(emailToContributor, ghUser, newContributor);
    }

    private static void putIntoEmailToContributorMap(MVMap<String, Contributor> emailToContributor, GHUser ghUser, Contributor contributor) {
        // Store in emailToContributor map to enable lookup at Co-authored-by handling
        String email = null;
        try {
            email = ghUser.getEmail();
        } catch (IOException e) {
            // Ignored
        }
        if (email == null) {
            email = ghUser.getLogin() + githubUsersEmailSuffix;
            Logger.trace("No email found for {}. Setting fallback email {}", ghUser, email);
        }
        Logger.trace("Added map entry {}", email);
        emailToContributor.put(email, contributor);
    }

    /**
     * Looks up the contributor data for the given co-author. Each combination of name and email is looked up only once.
     * If the co-author is in the ignoredUsers or ignoredEmails lists, an empty Optional is returned.
     *
     * @param linkedAccount provides the account GitHub links to the commit (null if unknown). Only called if the email is not yet known.
     * @return an Optional with the contributor data. If no GitHub account was found, the contributor has an empty URL.
     */
    private Optional<Contributor> lookupContributorData(MVMap<String, Contributor> emailToContributor, GitHub gitHub, String prNumber, String commitName, CoAuthor coAuthor, Supplier<GHUser> linkedAccount) {
        Logger.trace("Looking up {}", coAuthor);
        if (!alreadyChecked.add(coAuthor)) {
            Logger.trace("Already checked {}", coAuthor);
            return Optional.empty();
        }

        final String email = coAuthor.email;

        if (ignoredEmails.contains(email)) {
            Logger.trace("Ignored because of email: {}", coAuthor);
            return Optional.empty();
        }

        if (isIgnoredUser(coAuthor.name)) {
            Logger.trace("Ignored because of name: {}", coAuthor);
            return Optional.empty();
        }

        Matcher githubEmailMatcher = githubUsersEmail.matcher(email);
        String loginFromEmail = githubEmailMatcher.matches() ? githubEmailMatcher.group(1) : null;
        if (isIgnoredUser(loginFromEmail)) {
            Logger.trace("Ignored because of login {} in email: {}", loginFromEmail, coAuthor);
            return Optional.empty();
        }

        Contributor contributor = emailToContributor.get(email);
        if (contributor != null) {
            // We already know this email, just check whether we ignore this one
            String userId = contributor.getUserId();
            if (isIgnoredUser(userId)) {
                Logger.trace("Ignored because of userId {}: {}", userId, coAuthor);
                return Optional.empty();
            }
            return Optional.of(contributor);
        }

        GHUser user = ghLookup ? findUser(gitHub, coAuthor, loginFromEmail, linkedAccount) : null;

        if (user == null) {
            if (contributors.stream().anyMatch(existing -> existing.name.equalsIgnoreCase(coAuthor.name))) {
                Logger.trace("No user found for {}, but there is a contributor with the same name", coAuthor);
                return Optional.empty();
            }
            Logger.trace("No user found for {}. Using {} as fallback.", coAuthor, coAuthor.name);
            fallbacks.add(coAuthor.name);
            fallbackSources.put(coAuthor.name, new PRAppearance(prNumber, commitName));
            return Optional.of(new Contributor(coAuthor.name, "", "", commitName));
        }

        String login = user.getLogin();
        if (isIgnoredUser(login)) {
            Logger.trace("Ignored because of login {}: {}", login, coAuthor);
            return Optional.empty();
        }

        String name = null;
        try {
            name = user.getName();
        } catch (IOException e) {
            // handled later in the == null case
        }
        if (name == null || name.isBlank()) {
            Logger.debug("Could not get name for {}. Falling back to login {}", user, login);
            name = login;
        }
        name = name.trim();

        if (isIgnoredUser(name)) {
            Logger.trace("Ignored because of name {}: {}", name, coAuthor);
            return Optional.empty();
        }

        Contributor newContributor = new Contributor(name, user.getHtmlUrl().toString(), user.getAvatarUrl(), commitName);

        Logger.trace("Found user {} for {}", newContributor, coAuthor);

        if (!email.isEmpty()) {
            emailToContributor.put(email, newContributor);
        }
        return Optional.of(newContributor);
    }

    /**
     * Finds the GitHub account of the given co-author.
     *
     * @implNote Does not try the name or the local part of an arbitrary email as login: These accounts can belong to somebody else.
     *
     * @return null if no account was found
     */
    private GHUser findUser(GitHub gitHub, CoAuthor coAuthor, String loginFromEmail, Supplier<GHUser> linkedAccount) {
        String mappedLogin = loginMapping.get(coAuthor.name);
        if (mappedLogin != null) {
            GHUser user = getUser(gitHub, mappedLogin);
            if (user != null) {
                return user;
            }
        }

        GHUser user = linkedAccount.get();
        if (user != null) {
            return user;
        }

        if (loginFromEmail != null) {
            return getUser(gitHub, loginFromEmail);
        }

        if (coAuthor.email.isEmpty()) {
            return null;
        }

        user = searchUserByEmail(gitHub, coAuthor.email);
        if (user != null) {
            return user;
        }
        return searchUserByCommits(gitHub, coAuthor.email);
    }

    private static GHUser getUser(GitHub gitHub, String login) {
        try {
            return gitHub.getUser(login);
        } catch (IOException e) {
            Logger.trace("User not found for {}", login);
            return null;
        }
    }

    /**
     * @return the account GitHub links to the author of the given commit, null if there is none
     */
    private static GHUser getLinkedAuthor(GHRepository ghRepository, String sha) {
        try {
            return ghRepository.getCommit(sha).getAuthor();
        } catch (IOException e) {
            Logger.debug("Could not get author of commit {} from GitHub", sha, e);
            return null;
        }
    }

    /**
     * Finds accounts with a public email
     */
    private static GHUser searchUserByEmail(GitHub gitHub, String email) {
        try {
            PagedSearchIterable<GHUser> list = gitHub.searchUsers().q(email).list();
            if (list.getTotalCount() == 1) {
                return list.iterator().next();
            }
        } catch (GHException e) {
            Logger.debug("Could not search for users with email {}", email, e);
        }
        return null;
    }

    /**
     * Finds accounts with a private email: GitHub links the commits of the email to the account.
     */
    private static GHUser searchUserByCommits(GitHub gitHub, String email) {
        try {
            Iterator<GHCommit> commits = gitHub.searchCommits().authorEmail(email).list().withPageSize(maxCommitsToInspect).iterator();
            for (int i = 0; i < maxCommitsToInspect && commits.hasNext(); i++) {
                GHUser author = commits.next().getAuthor();
                if (author != null) {
                    return author;
                }
            }
        } catch (IOException | GHException e) {
            Logger.debug("Could not search for commits with author email {}", email, e);
        }
        return null;
    }
}
