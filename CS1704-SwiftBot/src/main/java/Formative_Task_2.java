import swiftbot.SwiftBotAPI;
import swiftbot.Button;
import swiftbot.ButtonFunction;
import swiftbot.Underlight;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Random;
import java.util.Scanner;

// Simon Swift – repeat the LED sequence on the robot buttons
public class Formative_Task_2 {

    // --- Hardware + level data ------------------------------------------------
    private static final SwiftBotAPI bot = SwiftBotAPI.INSTANCE;
    private static final Random random = new Random();
    private static final Scanner scanner = new Scanner(System.in);

    private static final Button[] buttons = {Button.A, Button.B, Button.X, Button.Y};
    private static final Underlight[] underlights = {
        Underlight.FRONT_LEFT, Underlight.BACK_LEFT, Underlight.FRONT_RIGHT, Underlight.BACK_RIGHT
    };
    private static final String[] colors = {"Red", "Green", "Blue", "Yellow"};
    private static final int[][] colorRGB = {{255, 0, 0}, {0, 255, 0}, {0, 0, 255}, {255, 255, 0}};
    private static final String[] levelDescriptions = {
        "slow lights + long pauses", "standard timing", "fast lights", "very fast", "auto replay"};

    private static final int[] displayDurations = {1200, 1000, 800, 600, 1000};
    private static final int[] pauseDurations = {400, 300, 200, 150, 300};

    // --- Game state -----------------------------------------------------------
    private static final ArrayList<Button> sequence = new ArrayList<>();
    private static volatile Button callbackPress;

    private static int score;
    private static int round;
    private static int lives;
    private static int level;
    private static boolean userQuit;

    // --- Entry point ----------------------------------------------------------
    public static void main(String[] args) {
        printBanner();
        initializeLEDs();
        enableAllButtons();
        boolean keepPlaying = true;
        while (keepPlaying) {
            resetGame();
            selectLevel();
            while (lives > 0) {
                printRoundInfo();
                addRandomButtonToSequence();
                showSequence();
                delay(300);
                if (!getUserSequence()) {
                    if (userQuit) {
                        gracefulExit();
                        keepPlaying = false;
                        break;
                    }
                    handleLifeLoss();
                    continue;
                }
                handleSuccess();
                if (round > 1 && (round - 1) % 5 == 0 && !askContinueOrQuit()) {
                    gracefulExit();
                    keepPlaying = false;
                    break;
                }
            }
            if (!keepPlaying) {
                break;
            }
            if (lives == 0) {
                gameOver();
                celebrateIfEligible();
                keepPlaying = askPlayAgain();
            }
        }
        turnOffAllLEDs();
        scanner.close();
        System.out.println("Thanks for playing!");
    }

    // --- Setup + menus --------------------------------------------------------
    private static void printBanner() {
        System.out.println("========================================");
        System.out.println("          Welcome to Simon Swift        ");
        System.out.println("========================================");
        System.out.println("Match the LED sequence using the robot buttons.");
        System.out.println("A=Red  B=Green  X=Blue  Y=Yellow");
        System.out.println("Levels:");
        System.out.println("  1) Easy – slow LEDs and long pauses");
        System.out.println("  2) Medium – normal timing");
        System.out.println("  3) Hard – faster LEDs and short pauses");
        System.out.println("  4) Expert – very fast display");
        System.out.println("  5) Automatic – sequence shown twice automatically\n");
    }

    private static void resetGame() {
        sequence.clear();
        score = 0;
        round = 1;
        lives = 3;
        level = 1;
        userQuit = false;
    }

    private static void selectLevel() {
        System.out.print("Pick a level (1-5, Enter for 1): ");
        String input = scanner.nextLine().trim();
        int chosen = input.isEmpty() ? 1 : parseLevel(input);
        level = chosen;
        System.out.println("Level " + level + ": " + describeLevel(level) + "\n");
        delay(300);
    }

    private static int parseLevel(String input) {
        try {
            int selected = Integer.parseInt(input);
            if (selected >= 1 && selected <= 5) {
                return selected;
            }
        } catch (NumberFormatException ignored) {
        }
        System.out.println("Invalid choice, using Level 1.");
        return 1;
    }

    private static String describeLevel(int lvl) {
        int idx = Math.max(1, Math.min(lvl, levelDescriptions.length)) - 1;
        return levelDescriptions[idx];
    }

    private static boolean askContinueOrQuit() {
        return promptYesNo("Reached round " + (round - 1) + ". Keep going? (y/n): ");
    }

    private static boolean askPlayAgain() {
        return promptYesNo("Play again? (y/n): ");
    }

    private static boolean promptYesNo(String prompt) {
        System.out.print(prompt);
        String input = scanner.nextLine().trim().toLowerCase();
        while (!input.matches("y|yes|n|no")) {
            System.out.print("Please enter y/n: ");
            input = scanner.nextLine().trim().toLowerCase();
        }
        return input.startsWith("y");
    }

    // --- Round flow -----------------------------------------------------------
    private static void printRoundInfo() {
        System.out.println("\n--- Round " + round + " ---");
        System.out.println("Score " + score + " | Lives " + lives + " | Level " + level);
        System.out.println("Sequence length: " + sequence.size());
    }

    private static void handleLifeLoss() {
        lives--;
        if (lives > 0) {
            System.out.println("Miss! Lives left: " + lives);
            delay(900);
        }
    }

    private static void handleSuccess() {
        score++;
        round++;
        System.out.println("Nice! Score " + score + " | Next round...");
        delay(600);
    }

    private static void celebrateIfEligible() {
        if (score >= 5) {
            celebrationDive();
        }
    }

    private static void gracefulExit() {
        System.out.println("See you again champ!");
        celebrateIfEligible();
    }

    // --- LED helpers ----------------------------------------------------------
    private static void initializeLEDs() {
        turnOffAllLEDs();
        for (int i = 0; i < underlights.length; i++) {
            bot.setUnderlight(underlights[i], colorRGB[i]);
            delay(150);
            bot.setUnderlight(underlights[i], new int[]{0, 0, 0});
        }
    }

    private static void enableAllButtons() {
        try {
            for (Button button : buttons) {
                try {
                    bot.disableButton(button);
                } catch (Exception ignored) {
                }
            }
            delay(60);
            for (Button button : buttons) {
                final Button btn = button;
                bot.enableButton(button, new ButtonFunction() {
                    @Override
                    public void run() {
                        callbackPress = btn;
                    }
                });
            }
        } catch (Exception e) {
            System.out.println("Button callback setup failed: " + e.getMessage());
        }
    }

    private static Button waitForPhysicalButtonPress() {
        callbackPress = null;
        long timeout = System.currentTimeMillis() + 30000;
        while (System.currentTimeMillis() < timeout) {
            Button press = callbackPress;
            if (press != null) {
                callbackPress = null;
                delay(180);
                return press;
            }
            Button polled = pollButtonLights();
            if (polled != null) {
                return polled;
            }
            if (checkConsoleQuit()) {
                return null;
            }
            delay(50);
        }
        System.out.println("No input detected.");
        return null;
    }

    private static Button pollButtonLights() {
        for (Button button : buttons) {
            try {
                if (bot.getButtonLightState(button)) {
                    delay(180);
                    return button;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static boolean checkConsoleQuit() {
        try {
            if (System.in.available() > 0) {
                String input = scanner.nextLine().trim().toUpperCase();
                if (input.equals("Q")) {
                    userQuit = true;
                    return true;
                }
            }
        } catch (IOException ignored) {
        }
        return false;
    }

    private static void turnOffAllLEDs() {
        for (Underlight led : underlights) {
            bot.setUnderlight(led, new int[]{0, 0, 0});
        }
    }

    private static Underlight getLEDForButton(Button button) {
        return underlights[findButtonIndex(button)];
    }

    private static int getColorIndexForButton(Button button) {
        return findButtonIndex(button);
    }

    private static int findButtonIndex(Button target) {
        for (int i = 0; i < buttons.length; i++) {
            if (buttons[i] == target) {
                return i;
            }
        }
        return 0;
    }

    // --- Sequence handling ----------------------------------------------------
    private static void addRandomButtonToSequence() {
        sequence.add(buttons[random.nextInt(buttons.length)]);
    }

    private static void showSequence() {
        System.out.println("Watch the lights...");
        turnOffAllLEDs();
        delay(120);
        int repeats = level == 5 ? 2 : 1;
        for (int r = 0; r < repeats; r++) {
            if (r > 0) {
                System.out.println("Auto replay...");
                delay(300);
            }
            for (int i = 0; i < sequence.size(); i++) {
                Button button = sequence.get(i);
                int colorIndex = getColorIndexForButton(button);
                Underlight led = underlights[colorIndex];
                bot.setUnderlight(led, colorRGB[colorIndex]);
                System.out.println(colors[colorIndex]);
                delay(getSequenceDisplayDelay());
                bot.setUnderlight(led, new int[]{0, 0, 0});
                if (i < sequence.size() - 1) {
                    delay(getPauseBetweenColors());
                }
            }
        }
        System.out.println("Your turn!");
    }

    private static long getSequenceDisplayDelay() {
        return displayDurations[levelIndex()];
    }

    private static long getPauseBetweenColors() {
        return pauseDurations[levelIndex()];
    }

    private static int levelIndex() {
        return Math.max(1, Math.min(level, displayDurations.length)) - 1;
    }

    private static boolean getUserSequence() {
        System.out.println("Repeat with the buttons (type q + Enter to quit).");
        for (int i = 0; i < sequence.size(); i++) {
            Button pressed = waitForPhysicalButtonPress();
            if (userQuit) {
                return false;
            }
            if (pressed == null) {
                System.out.println("No button detected. Try again.");
                i--;
                continue;
            }
            int colorIndex = getColorIndexForButton(pressed);
            Underlight led = underlights[colorIndex];
            bot.setUnderlight(led, colorRGB[colorIndex]);
            System.out.println("Pressed " + colors[colorIndex]);
            delay(320);
            bot.setUnderlight(led, new int[]{0, 0, 0});
            Button expected = sequence.get(i);
            if (!pressed.equals(expected)) {
                int expectedIndex = getColorIndexForButton(expected);
                System.out.println("Need " + colors[expectedIndex] + " but got " + colors[colorIndex]);
                return false;
            }
        }
        return true;
    }

    // --- Extras ---------------------------------------------------------------
    private static void blinkLEDsRandomOrder() {
        int[] order = {0, 1, 2, 3};
        for (int i = order.length - 1; i > 0; i--) {
            int j = random.nextInt(i + 1);
            int temp = order[i];
            order[i] = order[j];
            order[j] = temp;
        }
        for (int idx : order) {
            bot.setUnderlight(underlights[idx], colorRGB[idx]);
            delay(280);
            bot.setUnderlight(underlights[idx], new int[]{0, 0, 0});
            delay(180);
        }
    }

    private static void gameOver() {
        System.out.println("\n===== Game Over =====");
        System.out.println("Score: " + score);
        System.out.println("Round: " + round);
        System.out.println("Level: " + level);
    }

    private static void celebrationDive() {
        System.out.println("Celebration dive!");
        blinkLEDsRandomOrder();
        bot.move(100, 50, 2000);
        bot.move(0, 100, 1000);
        bot.move(100, 50, 2000);
        blinkLEDsRandomOrder();
        System.out.println("Celebration complete!");
    }

    private static void delay(long milliseconds) {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}



