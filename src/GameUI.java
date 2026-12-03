import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingWorker;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.ChangeEvent;
import javax.swing.event.ChangeListener;

/**
 * Swing UI: game type and matchup setup (Player 1 vs Player 2 local,
 * Player 1 vs CPU, CPU vs CPU spectator), legal-move guidance (in
 * both views), per-player countdown timers, synthesised sounds, and
 * peer-to-peer multiplayer. CPU searches run on a SwingWorker
 * background thread, never the event-dispatch thread. All rules live
 * in {@link GameController} and the engines; this class only wires
 * controls to it.
 */
public class GameUI extends JFrame {
    private final GameController controller = new GameController();
    private final CardLayout cards = new CardLayout();
    private final JPanel centerPanel = new JPanel(cards);
    private BoardPanel2D panel2d;
    private RayTracedPanel panel3d;
    private final JLabel statusLabel = new JLabel();
    private final JLabel whiteTimerLabel = new JLabel();
    private final JLabel blackTimerLabel = new JLabel();
    private final JTextArea moveList = new JTextArea(12, 22);
    private final JTextArea chatLog = new JTextArea(5, 22);
    private final JLabel netStatus = new JLabel("Local game (2 players)");
    private PeerConnection peer;
    private final JComboBox<String> modeBox = new JComboBox<String>(
            new String[] { "Checkers", "Chess" });
    private final JComboBox<String> viewBox = new JComboBox<String>(
            new String[] { "3D Ray Traced", "2D Board" });
    // Initial values match SceneBuilder.defaultLight() (azimuth ~56, elevation ~61).
    private final JSlider lightAzimuth = new JSlider(-180, 180, 56);
    private final JSlider lightElevation = new JSlider(12, 85, 61);
    private boolean gameOverAnnounced = false;
    private Timer clockTimer;
    private final JComboBox<String> matchupBox = new JComboBox<String>(new String[] {
            "Player 1 vs Player 2 (local)", "Player 1 vs CPU",
            "CPU vs CPU (spectator)" });
    private final JComboBox<String> sideBox = new JComboBox<String>(
            new String[] { "White", "Black" });
    private final JComboBox<String> difficultyBox = new JComboBox<String>(
            new String[] { "Easy", "Medium", "Hard" });
    private final JComboBox<String> paceBox = new JComboBox<String>(
            new String[] { "0.5s", "1.0s", "2.0s" });
    private final JButton pauseButton = new JButton("Pause");
    private final JButton resignButton = new JButton("Resign");
    private final JLabel thinkingLabel = new JLabel("CPU is thinking...");
    private boolean applyingSetup = false;
    private boolean cpuThinking = false;
    private boolean spectatorPaused = false;
    private Timer paceTimer;

    public GameUI() {
        super("Checkers & Chess - Ray Traced");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setLayout(new BorderLayout());
        difficultyBox.setSelectedIndex(1);
        paceBox.setSelectedIndex(1);
        thinkingLabel.setVisible(false);
        buildToolbar();
        buildCenter();
        buildSidePanel();
        pack();
        setLocationRelativeTo(null);
        controller.addChangeListener(new GameController.ChangeListener() {
            @Override
            public void onChange() {
                // CPU turns fire this from the background worker thread.
                SwingUtilities.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        refresh();
                    }
                });
            }
        });
        startClock();
        refresh();
    }

    private void buildToolbar() {
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT));
        bar.add(new JLabel("Game:"));
        bar.add(modeBox);
        bar.add(new JLabel("View:"));
        bar.add(viewBox);
        JButton newGame = new JButton("New Game");
        newGame.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                startNewGame(selectedMode());
            }
        });
        bar.add(newGame);
        resignButton.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                doResign();
            }
        });
        bar.add(resignButton);
        bar.add(new JLabel("Clock (min):"));
        final JSpinner minutes = new JSpinner(new SpinnerNumberModel(10, 1, 60, 1));
        minutes.addChangeListener(new ChangeListener() {
            @Override
            public void stateChanged(ChangeEvent e) {
                controller.setClockMinutes((Integer) minutes.getValue());
                refresh();
            }
        });
        bar.add(minutes);
        JCheckBox sound = new JCheckBox("Sound", true);
        sound.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                SoundEffects.setEnabled(((JCheckBox) e.getSource()).isSelected());
            }
        });
        bar.add(sound);
        JCheckBox hq = new JCheckBox("High quality 3D", true);
        hq.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                panel3d.setHighQuality(((JCheckBox) e.getSource()).isSelected());
            }
        });
        bar.add(hq);
        modeBox.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (!applyingSetup) {
                    startNewGame(selectedMode());
                }
            }
        });
        viewBox.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                showSelectedView();
            }
        });
        JPanel cpuBar = new JPanel(new FlowLayout(FlowLayout.LEFT));
        cpuBar.add(new JLabel("Matchup:"));
        cpuBar.add(matchupBox);
        cpuBar.add(new JLabel("Your side:"));
        cpuBar.add(sideBox);
        cpuBar.add(new JLabel("CPU difficulty:"));
        cpuBar.add(difficultyBox);
        cpuBar.add(new JLabel("Spectator pace:"));
        cpuBar.add(paceBox);
        cpuBar.add(pauseButton);
        thinkingLabel.setFont(new Font("SansSerif", Font.BOLD, 13));
        cpuBar.add(thinkingLabel);
        matchupBox.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (!applyingSetup) {
                    startNewGame(selectedMode());
                }
            }
        });
        sideBox.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                // A different human side is a different game.
                if (!applyingSetup
                        && selectedMatchup() == GameController.Matchup.PLAYER_VS_CPU) {
                    startNewGame(selectedMode());
                }
            }
        });
        difficultyBox.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (!applyingSetup && controller.matchup()
                        != GameController.Matchup.PLAYER_VS_PLAYER) {
                    // Applies to the current CPU game too; any search in
                    // flight for the old tier is discarded by generation.
                    controller.configureMatchup(controller.matchup(),
                            controller.humanSide(), selectedDifficulty());
                    scheduleCpuIfNeeded();
                }
            }
        });
        paceBox.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (!applyingSetup) {
                    scheduleCpuIfNeeded(); // next spectator delay uses it
                }
            }
        });
        pauseButton.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                spectatorPaused = !spectatorPaused;
                if (spectatorPaused && paceTimer != null) {
                    paceTimer.stop();
                }
                refresh();
                if (!spectatorPaused) {
                    scheduleCpuIfNeeded();
                }
            }
        });
        JPanel north = new JPanel(new GridLayout(2, 1));
        north.add(bar);
        north.add(cpuBar);
        add(north, BorderLayout.NORTH);
    }

    private GameController.Matchup selectedMatchup() {
        switch (matchupBox.getSelectedIndex()) {
            case 1: return GameController.Matchup.PLAYER_VS_CPU;
            case 2: return GameController.Matchup.CPU_VS_CPU;
            default: return GameController.Matchup.PLAYER_VS_PLAYER;
        }
    }

    private Side selectedSide() {
        return sideBox.getSelectedIndex() == 1 ? Side.BLACK : Side.WHITE;
    }

    private CpuDifficulty selectedDifficulty() {
        switch (difficultyBox.getSelectedIndex()) {
            case 0: return CpuDifficulty.EASY;
            case 2: return CpuDifficulty.HARD;
            default: return CpuDifficulty.MEDIUM;
        }
    }

    private int selectedPaceMs() {
        switch (paceBox.getSelectedIndex()) {
            case 0: return 500;
            case 2: return 2000;
            default: return 1000;
        }
    }

    private GameController.Mode selectedMode() {
        return modeBox.getSelectedIndex() == 0
                ? GameController.Mode.CHECKERS : GameController.Mode.CHESS;
    }

    private void buildCenter() {
        BoardPanel2D.ClickHandler clickHandler = new BoardPanel2D.ClickHandler() {
            @Override
            public void onSquareClicked(int row, int col) {
                handleSquareClick(row, col);
            }
        };
        panel2d = new BoardPanel2D(controller, clickHandler);
        panel3d = new RayTracedPanel(controller, new RayTracedPanel.ClickHandler() {
            @Override
            public void onSquareClicked(int row, int col) {
                handleSquareClick(row, col);
            }
        });
        centerPanel.add(panel3d, "3d");
        centerPanel.add(panel2d, "2d");
        add(centerPanel, BorderLayout.CENTER);
        JPanel statusBar = new JPanel(new FlowLayout(FlowLayout.LEFT));
        statusLabel.setFont(new Font("SansSerif", Font.BOLD, 13));
        statusBar.add(statusLabel);
        statusBar.add(new JLabel("  White:"));
        statusBar.add(whiteTimerLabel);
        statusBar.add(new JLabel("  Black:"));
        statusBar.add(blackTimerLabel);
        add(statusBar, BorderLayout.SOUTH);
    }

    private void buildSidePanel() {
        JPanel side = new JPanel(new BorderLayout());
        side.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
        JPanel lightPanel = new JPanel(new GridLayout(0, 1));
        lightPanel.setBorder(BorderFactory.createTitledBorder("Light"));
        lightPanel.add(new JLabel("Azimuth"));
        lightAzimuth.addChangeListener(new ChangeListener() {
            @Override
            public void stateChanged(ChangeEvent e) {
                updateLightFromSliders();
            }
        });
        lightPanel.add(lightAzimuth);
        lightPanel.add(new JLabel("Elevation"));
        lightElevation.addChangeListener(new ChangeListener() {
            @Override
            public void stateChanged(ChangeEvent e) {
                updateLightFromSliders();
            }
        });
        lightPanel.add(lightElevation);
        JButton resetView = new JButton("Reset camera / light");
        resetView.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                panel3d.resetView();
                lightAzimuth.setValue(56);
                lightElevation.setValue(61);
            }
        });
        lightPanel.add(resetView);
        side.add(lightPanel, BorderLayout.NORTH);
        moveList.setEditable(false);
        JScrollPane moves = new JScrollPane(moveList);
        moves.setBorder(BorderFactory.createTitledBorder("Moves"));
        side.add(moves, BorderLayout.CENTER);
        JPanel net = new JPanel(new GridLayout(0, 1));
        net.setBorder(BorderFactory.createTitledBorder("Multiplayer (direct P2P)"));
        net.add(netStatus);
        JPanel hostRow = new JPanel(new FlowLayout(FlowLayout.LEFT));
        final JTextField portField = new JTextField("50001", 6);
        JButton hostBtn = new JButton("Host");
        hostBtn.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                hostGame(parsePort(portField.getText()));
            }
        });
        hostRow.add(new JLabel("Port:"));
        hostRow.add(portField);
        hostRow.add(hostBtn);
        net.add(hostRow);
        JPanel joinRow = new JPanel(new FlowLayout(FlowLayout.LEFT));
        final JTextField hostField = new JTextField("localhost", 10);
        final JTextField joinPortField = new JTextField("50001", 6);
        JButton joinBtn = new JButton("Join");
        joinBtn.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                joinGame(hostField.getText(), parsePort(joinPortField.getText()));
            }
        });
        joinRow.add(hostField);
        joinRow.add(joinPortField);
        joinRow.add(joinBtn);
        net.add(joinRow);
        JButton disconnectBtn = new JButton("Disconnect");
        disconnectBtn.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                disconnect();
            }
        });
        net.add(disconnectBtn);
        chatLog.setEditable(false);
        JScrollPane chatScroll = new JScrollPane(chatLog);
        chatScroll.setPreferredSize(new Dimension(220, 80));
        net.add(chatScroll);
        JPanel chatRow = new JPanel(new BorderLayout());
        final JTextField chatField = new JTextField();
        JButton chatSend = new JButton("Send");
        ActionListener sendChat = new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                String text = chatField.getText().trim();
                if (!text.isEmpty()) {
                    chatLog.append("You: " + text + "\n");
                    if (peer != null) {
                        peer.sendChat(text);
                    }
                    chatField.setText("");
                }
            }
        };
        chatSend.addActionListener(sendChat);
        chatField.addActionListener(sendChat);
        chatRow.add(chatField, BorderLayout.CENTER);
        chatRow.add(chatSend, BorderLayout.EAST);
        net.add(chatRow);
        side.add(net, BorderLayout.SOUTH);
        add(side, BorderLayout.EAST);
    }

    private int parsePort(String text) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return 50001;
        }
    }

    private void updateLightFromSliders() {
        double az = lightAzimuth.getValue();
        double el = lightElevation.getValue();
        AreaLight current = panel3d.light();
        panel3d.setLight(current.moved(az, el, current.distance()));
    }

    private void showSelectedView() {
        boolean is3d = viewBox.getSelectedIndex() == 0;
        cards.show(centerPanel, is3d ? "3d" : "2d");
        if (is3d) {
            panel3d.start();
        }
    }

    private void startNewGame(GameController.Mode mode) {
        gameOverAnnounced = false;
        spectatorPaused = false;
        if (paceTimer != null) {
            paceTimer.stop();
        }
        GameController.Matchup matchup = selectedMatchup();
        if (matchup != GameController.Matchup.PLAYER_VS_PLAYER && peer != null) {
            disconnect(); // CPU games are local; no network peer
        }
        controller.newGame(mode);
        controller.configureMatchup(matchup, selectedSide(), selectedDifficulty());
        if (matchup != GameController.Matchup.PLAYER_VS_PLAYER) {
            controller.clearLocalSide();
            netStatus.setText(matchup == GameController.Matchup.CPU_VS_CPU
                    ? "CPU vs CPU (spectator)" : "Player 1 vs CPU ("
                            + selectedDifficulty().label() + ")");
        }
        if (peer != null && peer.isConnected()) {
            peer.sendNewGame(mode == GameController.Mode.CHECKERS ? "CHECKERS" : "CHESS");
        }
        showSelectedView();
        refresh();
        scheduleCpuIfNeeded();
    }

    // ----- CPU driver (background thread; spectator pace + pause) -----

    /**
     * Starts the next CPU turn when one is due. Spectator turns wait
     * the selected pace first; a search already in flight is never
     * duplicated, and its completion re-checks the current game, so a
     * new game started mid-think is picked up correctly.
     */
    private void scheduleCpuIfNeeded() {
        refreshSetupControls();
        if (cpuThinking || !controller.isCpuTurn()) {
            return;
        }
        if (controller.matchup() == GameController.Matchup.CPU_VS_CPU) {
            if (spectatorPaused) {
                return;
            }
            if (paceTimer != null) {
                paceTimer.stop();
            }
            paceTimer = new Timer(selectedPaceMs(), new ActionListener() {
                @Override
                public void actionPerformed(ActionEvent e) {
                    if (!spectatorPaused && controller.isCpuTurn()) {
                        startCpuWorker();
                    }
                }
            });
            paceTimer.setRepeats(false);
            paceTimer.start();
        } else {
            startCpuWorker();
        }
    }

    private void startCpuWorker() {
        if (cpuThinking) {
            return;
        }
        cpuThinking = true;
        thinkingLabel.setVisible(true);
        refreshSetupControls();
        new SwingWorker<GameController.CpuTurnResult, Void>() {
            @Override
            protected GameController.CpuTurnResult doInBackground() {
                return controller.playCpuTurn(); // search, off the EDT
            }

            @Override
            protected void done() {
                cpuThinking = false;
                thinkingLabel.setVisible(false);
                GameController.CpuTurnResult result = null;
                try {
                    result = get();
                } catch (Exception e) {
                    statusLabel.setText("CPU error: " + e.getMessage());
                }
                if (result != null && !controller.isGameOver()) {
                    if (result.givesCheck) {
                        SoundEffects.playCheck();
                    } else if (result.wasCapture) {
                        SoundEffects.playCapture();
                    } else {
                        SoundEffects.playMove();
                    }
                }
                refresh();
                if (controller.isGameOver() && !gameOverAnnounced
                        && controller.matchup()
                                != GameController.Matchup.PLAYER_VS_PLAYER) {
                    gameOverAnnounced = true;
                    announceGameOver(); // win/draw sound included
                    return;
                }
                scheduleCpuIfNeeded();
            }
        }.execute();
    }

    private void refreshSetupControls() {
        GameController.Matchup matchup = selectedMatchup();
        sideBox.setEnabled(matchup == GameController.Matchup.PLAYER_VS_CPU);
        difficultyBox.setEnabled(matchup != GameController.Matchup.PLAYER_VS_PLAYER);
        paceBox.setEnabled(matchup == GameController.Matchup.CPU_VS_CPU);
        pauseButton.setEnabled(matchup == GameController.Matchup.CPU_VS_CPU);
        pauseButton.setText(spectatorPaused ? "Resume" : "Pause");
        resignButton.setEnabled(controller.matchup()
                != GameController.Matchup.CPU_VS_CPU && !controller.isGameOver());
    }

    private void startClock() {
        clockTimer = new Timer(200, new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                controller.tick(200);
                refreshTimers();
                if (controller.isGameOver() && !gameOverAnnounced) {
                    gameOverAnnounced = true;
                    announceGameOver();
                }
            }
        });
        clockTimer.start();
    }

    private void refreshTimers() {
        whiteTimerLabel.setText(formatTime(controller.remainingMs(Side.WHITE)));
        blackTimerLabel.setText(formatTime(controller.remainingMs(Side.BLACK)));
    }

    private static String formatTime(long ms) {
        long totalSeconds = Math.max(0, ms / 1000);
        return String.format("%d:%02d", totalSeconds / 60, totalSeconds % 60);
    }

    private void handleSquareClick(int row, int col) {
        GameController.ClickResult result = controller.click(row, col);
        if (result.outcome == GameController.ClickOutcome.MOVED) {
            if (result.givesCheck) {
                SoundEffects.playCheck();
            } else if (result.wasCapture) {
                SoundEffects.playCapture();
            } else {
                SoundEffects.playMove();
            }
            if (peer != null && peer.isConnected() && result.notation != null) {
                peer.sendMove(result.notation);
            }
            if (controller.isGameOver() && !gameOverAnnounced) {
                gameOverAnnounced = true;
                announceGameOver();
            }
        } else if (result.outcome == GameController.ClickOutcome.NEED_PROMOTION) {
            askPromotion();
        } else if (result.outcome == GameController.ClickOutcome.ILLEGAL) {
            SoundEffects.playIllegal();
        }
        refresh();
        scheduleCpuIfNeeded();
    }

    private void askPromotion() {
        String[] options = { "Queen", "Rook", "Bishop", "Knight" };
        int choice = JOptionPane.showOptionDialog(this,
                "Promote the pawn to:", "Promotion",
                JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE,
                null, options, options[0]);
        int[] types = { ChessPiece.QUEEN, ChessPiece.ROOK,
                ChessPiece.BISHOP, ChessPiece.KNIGHT };
        if (choice < 0) {
            controller.cancelPromotion();
            return;
        }
        GameController.ClickResult result = controller.applyPromotion(types[choice]);
        if (result.outcome == GameController.ClickOutcome.MOVED) {
            if (result.givesCheck) {
                SoundEffects.playCheck();
            } else if (result.wasCapture) {
                SoundEffects.playCapture();
            } else {
                SoundEffects.playMove();
            }
            if (peer != null && peer.isConnected() && result.notation != null) {
                peer.sendMove(result.notation);
            }
        }
        refresh();
        scheduleCpuIfNeeded();
    }

    private void doResign() {
        if (controller.isGameOver()
                || controller.matchup() == GameController.Matchup.CPU_VS_CPU) {
            return; // spectators stop a game with New Game, not resignation
        }
        // Against the CPU the human resigns even on the CPU's turn; a
        // search still in flight is then discarded as game-over.
        Side winner = controller.matchup() == GameController.Matchup.PLAYER_VS_CPU
                ? controller.humanSide().opponent()
                : controller.sideToMove().opponent();
        controller.resign(winner);
        if (peer != null && peer.isConnected()) {
            peer.sendResign();
        }
        SoundEffects.playDraw();
        gameOverAnnounced = true;
        announceGameOver();
        refresh();
    }

    private void announceGameOver() {
        String text = controller.outcomeText();
        if (text.startsWith("Draw")) {
            SoundEffects.playDraw();
        } else {
            SoundEffects.playWin();
        }
        JOptionPane.showMessageDialog(this, text, "Game over",
                JOptionPane.INFORMATION_MESSAGE);
    }

    private void refresh() {
        refreshSetupControls();
        statusLabel.setText(controller.statusText());
        refreshTimers();
        StringBuilder sb = new StringBuilder();
        java.util.List<String> history = controller.moveHistory();
        for (int i = 0; i < history.size(); i++) {
            if (controller.mode() == GameController.Mode.CHESS && i % 2 == 0) {
                sb.append((i / 2 + 1)).append(". ");
            }
            sb.append(history.get(i)).append(' ');
            if (controller.mode() == GameController.Mode.CHESS && i % 2 == 1) {
                sb.append('\n');
            }
            if (controller.mode() == GameController.Mode.CHECKERS && i % 2 == 1) {
                sb.append('\n');
            }
        }
        moveList.setText(sb.toString());
        moveList.setCaretPosition(moveList.getDocument().getLength());
    }

    // ----- Multiplayer -----

    private PeerConnection.Listener peerListener(final boolean isHost) {
        return new PeerConnection.Listener() {
            @Override
            public void onConnected(final String remote) {
                SwingUtilities.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        netStatus.setText("Connected: " + remote
                                + (isHost ? " (you host)" : " (you joined)"));
                        // Host takes the first-moving side.
                        Side local = controller.mode() == GameController.Mode.CHECKERS
                                ? (isHost ? Side.BLACK : Side.WHITE)
                                : (isHost ? Side.WHITE : Side.BLACK);
                        controller.setLocalSide(local, isHost);
                        if (peer != null) {
                            peer.sendHello(controller.mode() == GameController.Mode.CHECKERS
                                    ? "CHECKERS" : "CHESS");
                        }
                        refresh();
                    }
                });
            }

            @Override
            public void onMove(final String notation) {
                SwingUtilities.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        if (!controller.applyRemoteMove(notation)) {
                            netStatus.setText("Rejected remote move: " + notation
                                    + " (" + controller.lastError() + ")");
                        }
                        refresh();
                    }
                });
            }

            @Override
            public void onNewGame(final String mode) {
                SwingUtilities.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        gameOverAnnounced = false;
                        controller.newGame("CHESS".equalsIgnoreCase(mode)
                                ? GameController.Mode.CHESS : GameController.Mode.CHECKERS);
                        applyingSetup = true;
                        modeBox.setSelectedIndex(controller.mode()
                                == GameController.Mode.CHECKERS ? 0 : 1);
                        applyingSetup = false;
                        refresh();
                    }
                });
            }

            @Override
            public void onResign() {
                SwingUtilities.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        // The peer resigned, so the local side wins
                        // whatever the turn state is.
                        Side local = controller.localSide();
                        controller.resign(local == null
                                ? controller.sideToMove().opponent() : local);
                        gameOverAnnounced = true;
                        announceGameOver();
                        refresh();
                    }
                });
            }

            @Override
            public void onChat(final String text) {
                SwingUtilities.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        chatLog.append("Peer: " + text + "\n");
                    }
                });
            }

            @Override
            public void onDisconnected(final String reason) {
                SwingUtilities.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        netStatus.setText("Disconnected: " + reason);
                        controller.clearLocalSide();
                        refresh();
                    }
                });
            }
        };
    }

    private void ensurePlayerVsPlayer() {
        applyingSetup = true;
        matchupBox.setSelectedIndex(0);
        applyingSetup = false;
        controller.configureMatchup(GameController.Matchup.PLAYER_VS_PLAYER,
                null, selectedDifficulty());
    }

    private void hostGame(int port) {
        ensurePlayerVsPlayer();
        disconnect();
        peer = new PeerConnection(peerListener(true));
        netStatus.setText("Hosting on port " + port + " - waiting for a peer...");
        peer.host(port);
    }

    private void joinGame(String host, int port) {
        ensurePlayerVsPlayer();
        disconnect();
        peer = new PeerConnection(peerListener(false));
        netStatus.setText("Connecting to " + host + ":" + port + "...");
        peer.join(host, port);
    }

    private void disconnect() {
        if (peer != null) {
            peer.close();
            peer = null;
        }
        controller.clearLocalSide();
        netStatus.setText("Local game (2 players)");
    }

    /** Shows the UI. Called on the event-dispatch thread by Main. */
    public void showUI() {
        setVisible(true);
        panel3d.start();
    }
}

