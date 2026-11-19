using System.Windows;
using System.Windows.Input;

namespace StockMovementAnalyzer.Windows;

public partial class LogsWindow : Window
{
    public LogsWindow() => InitializeComponent();

    private void Close_Click(object sender, RoutedEventArgs e) => Close();

    private void Window_PreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Escape) Close();
    }
}
