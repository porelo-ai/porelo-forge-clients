package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Runs the fake as its own process, for a caller in another language or process: it generates a
 * board, starts the fake, prints {@code fake GitHub at <base>} once it listens, and runs until its
 * standard input closes or the process is stopped.
 */
public final class FakeGitHubMain {
    /** The line printed once the fake listens, followed by its base. */
    static final String LISTENING = "fake GitHub at ";

    static final String USAGE =
            "Usage: (--size small|real|large | --shape <shape.json>) [--seed <n>] [--org <login>]"
                    + " [--project <number>] [--port <n>] [--wait <factor>]";

    private FakeGitHubMain() {}

    /**
     * What the process was asked for.
     *
     * @param shape the board's shape
     * @param seed the generator's seed
     * @param org the organization's login
     * @param project the project's number
     * @param port the port to listen on, 0 for a free one
     * @param waitFactor the share of the charged time the fake waits
     */
    record Options(
            BoardShape shape, long seed, String org, int project, int port, double waitFactor) {
        Options {
            Objects.requireNonNull(shape, "shape");
            Objects.requireNonNull(org, "org");
            if (port < 0 || port > 65535) throw new IllegalArgumentException("Expected a port");
            if (waitFactor < 0)
                throw new IllegalArgumentException("Expected a wait factor of 0 or more");
        }

        CostModel cost() {
            return CostModel.measured().waiting(waitFactor);
        }
    }

    /** Starts the fake from the arguments and serves until standard input closes. */
    public static void main(String[] args) throws IOException {
        Options options;
        try {
            options = parse(args);
        } catch (IllegalArgumentException refused) {
            System.err.println(refused.getMessage());
            System.err.println(USAGE);
            System.exit(2);
            return;
        }
        Board board =
                BoardGenerator.generate(
                        options.org(),
                        options.project(),
                        options.shape(),
                        options.seed(),
                        Clock.systemUTC());
        run(board, options, System.in, System.out);
    }

    /** Reads the arguments, failing on any it does not know or a missing value. */
    static Options parse(String[] args) {
        @Nullable BoardShape shape = null;
        long seed = 1;
        String org = "fake-org";
        int project = 1;
        int port = 0;
        double wait = 0;
        for (int at = 0; at < args.length; at += 2) {
            String name = args[at];
            if (at + 1 >= args.length) throw new IllegalArgumentException(name + " needs a value");
            String value = args[at + 1];
            try {
                switch (name) {
                    case "--size" -> {
                        if (shape != null)
                            throw new IllegalArgumentException("Give one --size or --shape");
                        shape =
                                switch (value) {
                                    case "small" -> BoardShape.small();
                                    case "real" -> BoardShape.real();
                                    case "large" -> BoardShape.large();
                                    default ->
                                            throw new IllegalArgumentException(
                                                    "Unknown size " + value);
                                };
                    }
                    case "--shape" -> {
                        if (shape != null)
                            throw new IllegalArgumentException("Give one --size or --shape");
                        shape = shape(Path.of(value));
                    }
                    case "--seed" -> seed = Long.parseLong(value);
                    case "--org" -> org = value;
                    case "--project" -> project = Integer.parseInt(value);
                    case "--port" -> port = Integer.parseInt(value);
                    case "--wait" -> wait = Double.parseDouble(value);
                    default -> throw new IllegalArgumentException("Unknown argument " + name);
                }
            } catch (NumberFormatException notANumber) {
                throw new IllegalArgumentException(name + " needs a number: " + value, notANumber);
            }
        }
        if (shape == null) throw new IllegalArgumentException("Give --size or --shape");
        if (org.isBlank()) throw new IllegalArgumentException("--org needs a login");
        return new Options(shape, seed, org, project, port, wait);
    }

    private static BoardShape shape(Path file) {
        try {
            return new ObjectMapper().readValue(file.toFile(), BoardShape.class);
        } catch (IOException unreadable) {
            throw new IllegalArgumentException(
                    "Cannot read the shape " + file + ": " + unreadable.getMessage(), unreadable);
        }
    }

    /**
     * Serves the board as the options ask, prints the line naming its base, and returns once the
     * input closes, the fake stopped.
     */
    static void run(Board board, Options options, InputStream in, PrintStream out)
            throws IOException {
        try (FakeGitHub github = FakeGitHub.start(board, options.cost(), options.port())) {
            Thread stop = new Thread(github::close, "fake-github-stop");
            Runtime.getRuntime().addShutdownHook(stop);
            out.println(LISTENING + github.base());
            out.flush();
            byte[] ignored = new byte[512];
            while (in.read(ignored) >= 0) {
                // Whatever arrives is no command; only the input's end stops the fake.
            }
            try {
                Runtime.getRuntime().removeShutdownHook(stop);
            } catch (IllegalStateException shuttingDown) {
                // The process is stopping, and its hook closes the fake.
            }
        }
    }
}
