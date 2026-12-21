import('node:child_process').then(({ exec }) => {
  exec('npx --prefix "D:\\Full Stack\\Project\\OrynX\\frontend" tsc --noEmit', (error, stdout, stderr) => {
    if (error) {
      console.log('Error:', error.message);
      console.log('Stderr:', stderr);
    }
    console.log('Stdout:', stdout);
  });
});