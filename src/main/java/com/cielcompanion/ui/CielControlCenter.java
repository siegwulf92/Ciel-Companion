package com.cielcompanion.ui;

import com.cielcompanion.service.Settings;
import com.cielcompanion.service.PersonalCalendarService;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JCheckBox;
import javax.swing.JSpinner;
import javax.swing.SpinnerNumberModel;
import javax.swing.JTextField;
import javax.swing.JPanel;
import javax.swing.JOptionPane;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Desktop;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** Small, owner-safe settings surface; secrets remain in secrets.properties. */
public final class CielControlCenter {
    private static JFrame frame;

    private CielControlCenter() { }

    public static void show() {
        if (frame != null) {
            frame.setVisible(true);
            frame.toFront();
            return;
        }
        frame = new JFrame("Ciel Control Center");
        frame.setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
        frame.setSize(620, 520);
        frame.setLocationByPlatform(true);

        JComboBox<String> provider = new JComboBox<>(new String[]{"local", "breeze", "azure"});
        provider.setSelectedItem(Settings.getTtsPrimaryProvider());
        JTextField localVoice = new JTextField(Settings.getLocalTtsVoiceName(), 24);
        JTextField localLanguage = new JTextField(Settings.getLocalTtsLanguageCode(), 10);
        JSpinner localRate = new JSpinner(new SpinnerNumberModel(Settings.getLocalTtsRate(), -10, 10, 1));
        JTextField breezeVoice = new JTextField(Settings.getBreezeVoiceId(), 24);
        JCheckBox prefetch = new JCheckBox("Prefetch reusable Breeze lines", Settings.isBreezePrefetchEnabled());

        JPanel voice = new JPanel(new GridBagLayout());
        voice.setBorder(BorderFactory.createTitledBorder("Voice profile (non-secret)"));
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(5, 6, 5, 6);
        c.anchor = GridBagConstraints.WEST;
        addRow(voice, c, 0, "Primary provider", provider);
        addRow(voice, c, 1, "Local Windows voice", localVoice);
        addRow(voice, c, 2, "Local language", localLanguage);
        addRow(voice, c, 3, "Local rate (-10..10)", localRate);
        addRow(voice, c, 4, "Breeze voice id", breezeVoice);
        c.gridx = 1; c.gridy = 5; c.gridwidth = 2; voice.add(prefetch, c);

        PersonalCalendarService calendar = new PersonalCalendarService();
        PersonalCalendarPanelModel calendarModel = new PersonalCalendarPanelModel(calendar);
        JTextField occasionName = new JTextField(16);
        JComboBox<String> occasionKind = new JComboBox<>(new String[]{"birthday", "anniversary", "occasion"});
        JSpinner occasionMonth = new JSpinner(new SpinnerNumberModel(1, 1, 12, 1));
        JSpinner occasionDay = new JSpinner(new SpinnerNumberModel(1, 1, 31, 1));
        JPanel personal = new JPanel(new GridBagLayout());
        personal.setBorder(BorderFactory.createTitledBorder("Personal calendar (local only)"));
        addRow(personal, c, 0, "Name", occasionName);
        addRow(personal, c, 1, "Kind", occasionKind);
        addRow(personal, c, 2, "Month / day", occasionMonth);
        c.gridx = 1; c.gridy = 3; c.gridwidth = 2; personal.add(occasionDay, c);
        JButton saveOccasion = new JButton("Save / edit");
        JButton deleteOccasion = new JButton("Remove");
        JButton listOccasions = new JButton("List");
        JPanel occasionButtons = new JPanel(new FlowLayout(FlowLayout.LEFT));
        occasionButtons.add(saveOccasion); occasionButtons.add(deleteOccasion); occasionButtons.add(listOccasions);
        c.gridx = 1; c.gridy = 4; c.gridwidth = 2; personal.add(occasionButtons, c);
        saveOccasion.addActionListener(event -> {
            PersonalCalendarService.Result result = calendarModel.save(frame, occasionName.getText(), String.valueOf(occasionKind.getSelectedItem()), (Integer) occasionMonth.getValue(), (Integer) occasionDay.getValue());
            if (result.ok()) JOptionPane.showMessageDialog(frame, "Saved locally.", "Ciel", JOptionPane.INFORMATION_MESSAGE);
            else if (!result.confirmationRequired()) JOptionPane.showMessageDialog(frame, "Not saved: " + result.reason(), "Ciel", JOptionPane.WARNING_MESSAGE);
        });
        deleteOccasion.addActionListener(event -> {
            PersonalCalendarService.Result result = calendarModel.remove(frame, occasionName.getText(), String.valueOf(occasionKind.getSelectedItem()));
            if (result.ok()) JOptionPane.showMessageDialog(frame, "Removed locally.", "Ciel", JOptionPane.INFORMATION_MESSAGE);
        });
        listOccasions.addActionListener(event -> JOptionPane.showMessageDialog(frame, calendarModel.summary(), "Ciel", JOptionPane.INFORMATION_MESSAGE));

        JLabel hint = new JLabel("Ciel keeps secrets and API keys outside this profile.");
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton save = new JButton("Save profile");
        JButton open = new JButton("Open profile folder");
        bottom.add(hint); bottom.add(open); bottom.add(save);
        save.addActionListener(event -> {
            try {
                Path path = profilePath();
                Properties properties = new Properties();
                if (Files.isRegularFile(path)) try (var in = Files.newInputStream(path)) { properties.load(in); }
                properties.setProperty("ciel.tts.primaryProvider", String.valueOf(provider.getSelectedItem()));
                properties.setProperty("ciel.localTts.voiceName", localVoice.getText().trim());
                properties.setProperty("ciel.localTts.languageCode", localLanguage.getText().trim());
                properties.setProperty("ciel.localTts.rate", String.valueOf(localRate.getValue()));
                properties.setProperty("breeze.tts.voiceId", breezeVoice.getText().trim());
                properties.setProperty("breeze.tts.prefetch", Boolean.toString(prefetch.isSelected()));
                Files.createDirectories(path.getParent());
                Path temp = path.resolveSibling(path.getFileName() + ".tmp");
                try (OutputStream out = Files.newOutputStream(temp)) { properties.store(out, "Ciel user profile; secrets belong in secrets.properties"); }
                Files.move(temp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                Settings.reloadIfChanged();
                JOptionPane.showMessageDialog(frame, "Saved and reloaded: " + path, "Ciel", JOptionPane.INFORMATION_MESSAGE);
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(frame, "Profile could not be saved: " + ex.getClass().getSimpleName(), "Ciel", JOptionPane.ERROR_MESSAGE);
            }
        });
        open.addActionListener(event -> {
            try { Files.createDirectories(profilePath().getParent()); Desktop.getDesktop().open(profilePath().getParent().toFile()); }
            catch (IOException ex) { JOptionPane.showMessageDialog(frame, "Profile folder is unavailable.", "Ciel", JOptionPane.ERROR_MESSAGE); }
        });
        JPanel center = new JPanel(new BorderLayout());
        center.add(voice, BorderLayout.NORTH);
        center.add(personal, BorderLayout.CENTER);
        frame.add(center, BorderLayout.CENTER);
        frame.add(bottom, BorderLayout.SOUTH);
        frame.setVisible(true);
    }

    private static void addRow(JPanel panel, GridBagConstraints c, int row, String label, java.awt.Component component) {
        c.gridx = 0; c.gridy = row; c.gridwidth = 1; panel.add(new JLabel(label), c);
        c.gridx = 1; c.gridy = row; c.gridwidth = 2; c.fill = GridBagConstraints.HORIZONTAL; c.weightx = 1; panel.add(component, c);
        c.fill = GridBagConstraints.NONE; c.weightx = 0;
    }

    private static Path profilePath() {
        String configured = System.getenv("CIEL_PROFILE_PATH");
        return configured != null && !configured.isBlank() ? Path.of(configured)
                : Path.of(System.getProperty("user.home"), ".cielcompanion", "profile.properties");
    }
}
