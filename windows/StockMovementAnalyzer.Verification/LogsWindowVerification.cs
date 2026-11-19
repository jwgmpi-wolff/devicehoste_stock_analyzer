using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Threading;
using StockMovementAnalyzer.Windows;

internal static class LogsWindowVerification
{
    public static void Run()
    {
        Exception? failure = null;
        var thread = new Thread(() =>
        {
            try
            {
                var context = new LogContext();
                var owner = new Window { ShowInTaskbar = false, Left = -10000, Top = -10000, Width = 200, Height = 100 };
                owner.Show();
                try
                {
                    var logs = new LogsWindow { Owner = owner, DataContext = context, WindowStartupLocation = WindowStartupLocation.Manual,
                        Left = -10000, Top = -10000 };
                    logs.Show();
                    var discovery = (TextBox)logs.FindName("ModelDiscoveryLog");
                    var training = (TextBox)logs.FindName("TrainingLog");
                    Require(((TextBox)logs.FindName("PriceRefreshLog")).Text == context.RefreshDetails,
                        "Logs must display the latest provider-specific price refresh outcomes.");
                    Require(discovery.IsReadOnly && training.IsReadOnly && discovery.Text == context.TrainingModelStatus &&
                            training.Text == context.TrainingStatus, "Logs must display selectable, read-only diagnostics.");
                    context.TrainingStatus = "Isolated fixture: training completed.";
                    Dispatcher.CurrentDispatcher.Invoke(() => { }, DispatcherPriority.DataBind);
                    Require(training.Text == context.TrainingStatus, "An open Logs view must update as training status changes.");
                    logs.Close();
                    var reopened = new LogsWindow { Owner = owner, DataContext = context, WindowStartupLocation = WindowStartupLocation.Manual,
                        Left = -10000, Top = -10000 };
                    reopened.Show();
                    Require(((TextBox)reopened.FindName("TrainingLog")).Text == context.TrainingStatus,
                        "Reopening Logs must retain the latest status.");
                    owner.Close();
                    Require(!reopened.IsVisible, "Closing the main window must also close its Logs view.");
                }
                finally { owner.Close(); }
            }
            catch (Exception error) { failure = error; }
            finally { Dispatcher.CurrentDispatcher.InvokeShutdown(); }
        });
        thread.SetApartmentState(ApartmentState.STA);
        thread.Start();
        thread.Join();
        if (failure is not null) throw new InvalidOperationException("Logs view verification failed.", failure);
    }

    private static void Require(bool condition, string message)
    {
        if (!condition) throw new InvalidOperationException(message);
    }

    private sealed class LogContext : INotifyPropertyChanged
    {
        private string trainingStatus = "Isolated fixture: no training runs.";
        public string Status => "Isolated fixture: ready.";
        public string RefreshDetails => "Isolated fixture: one available price, one denied request.";
        public string TrainingModelStatus => "Isolated fixture: model discovery details.";
        public string TrainingStatus
        {
            get => trainingStatus;
            set { trainingStatus = value; PropertyChanged?.Invoke(this, new(nameof(TrainingStatus))); }
        }
        public event PropertyChangedEventHandler? PropertyChanged;
    }
}
