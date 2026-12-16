import { exec } from 'child_process';
exec('cd "D:\\Full Stack\\Project\\OrynX\\frontend" && npx tsc --noEmit', (error, stdout, stderr) => {
  if (error) {
    console.log('Error:', error.message);
    console.log('Stderr:', stderr);
  }
  console.log('Stdout:', stdout);
});